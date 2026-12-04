package net.sculknet.sculklink.transport;

import net.sculknet.sculklink.SculkLink;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.StringReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class UpnpPortMapper {
    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final String MSEARCH =
        "M-SEARCH * HTTP/1.1\r\n" +
        "HOST: 239.255.255.250:1900\r\n" +
        "MAN: \"ssdp:discover\"\r\n" +
        "MX: 2\r\n" +
        "ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n";

    private static final List<String> SUPPORTED_SERVICES = List.of(
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANPPPConnection:1",
        "urn:schemas-upnp-org:service:WANIPConnection:2"
    );

    private final HttpClient httpClient;
    private volatile Mapping activeMapping;

    public UpnpPortMapper(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public Optional<Mapping> mapTcpPort(int localPort) {
        try {
            String location = discoverGatewayLocation();
            if (location == null) {
                SculkLink.LOGGER.info("UPnP gateway not found on local network");
                return Optional.empty();
            }
            ServiceInfo service = fetchControlService(location);
            if (service == null) {
                SculkLink.LOGGER.info("UPnP WANIPConnection/WANPPPConnection service not found");
                return Optional.empty();
            }
            String localIp = findLocalIpv4();
            if (localIp == null) {
                return Optional.empty();
            }
            if (!addPortMapping(service, localIp, localPort, localPort)) {
                return Optional.empty();
            }
            String externalIp = getExternalIp(service);
            if (externalIp == null || externalIp.isBlank()) {
                deletePortMapping(service, localPort);
                return Optional.empty();
            }
            Mapping mapping = new Mapping(service, externalIp, localPort);
            activeMapping = mapping;
            SculkLink.LOGGER.info("UPnP mapped direct endpoint {}:{}", externalIp, localPort);
            return Optional.of(mapping);
        } catch (Exception e) {
            SculkLink.LOGGER.info("UPnP port mapping unavailable: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public void unmapActive() {
        Mapping mapping = activeMapping;
        activeMapping = null;
        if (mapping != null) {
            try {
                deletePortMapping(mapping.service(), mapping.externalPort());
                SculkLink.LOGGER.info("Removed UPnP port mapping for port {}", mapping.externalPort());
            } catch (Exception e) {
                SculkLink.LOGGER.debug("Failed to remove UPnP port mapping: {}", e.getMessage());
            }
        }
    }

    public Optional<Mapping> getActiveMapping() {
        return Optional.ofNullable(activeMapping);
    }

    private String discoverGatewayLocation() {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(2000);
            byte[] data = MSEARCH.getBytes(StandardCharsets.UTF_8);
            DatagramPacket sendPacket = new DatagramPacket(data, data.length, InetAddress.getByName(SSDP_ADDR), SSDP_PORT);
            socket.send(sendPacket);

            byte[] buf = new byte[4096];
            DatagramPacket recv = new DatagramPacket(buf, buf.length);
            socket.receive(recv);
            String response = new String(recv.getData(), 0, recv.getLength(), StandardCharsets.UTF_8);
            for (String line : response.split("\\r?\\n")) {
                if (line.regionMatches(true, 0, "LOCATION:", 0, "LOCATION:".length())) {
                    return line.substring("LOCATION:".length()).trim();
                }
            }
        } catch (IOException e) {
            SculkLink.LOGGER.debug("SSDP gateway discovery timed out or failed: {}", e.getMessage());
        }
        return null;
    }

    private ServiceInfo fetchControlService(String locationUrl) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(locationUrl))
            .timeout(Duration.ofSeconds(4))
            .GET()
            .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            return null;
        }
        Document doc = parseXml(resp.body());
        URI baseUri = URI.create(locationUrl);
        NodeList services = doc.getElementsByTagName("service");
        for (String wantedType : SUPPORTED_SERVICES) {
            for (int i = 0; i < services.getLength(); i++) {
                if (!(services.item(i) instanceof Element serviceEl)) {
                    continue;
                }
                String type = childText(serviceEl, "serviceType");
                if (!wantedType.equals(type)) {
                    continue;
                }
                String controlUrl = childText(serviceEl, "controlURL");
                if (controlUrl != null && !controlUrl.isBlank()) {
                    return new ServiceInfo(baseUri.resolve(controlUrl.trim()), wantedType);
                }
            }
        }
        return null;
    }

    private boolean addPortMapping(ServiceInfo service, String internalClient, int internalPort, int externalPort) throws Exception {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("NewRemoteHost", "");
        args.put("NewExternalPort", String.valueOf(externalPort));
        args.put("NewProtocol", "TCP");
        args.put("NewInternalPort", String.valueOf(internalPort));
        args.put("NewInternalClient", internalClient);
        args.put("NewEnabled", "1");
        args.put("NewPortMappingDescription", "SculkLink");
        args.put("NewLeaseDuration", "0");
        HttpResponse<String> resp = sendSoap(service, "AddPortMapping", args);
        return resp.statusCode() >= 200 && resp.statusCode() < 300;
    }

    private void deletePortMapping(ServiceInfo service, int externalPort) throws Exception {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("NewRemoteHost", "");
        args.put("NewExternalPort", String.valueOf(externalPort));
        args.put("NewProtocol", "TCP");
        sendSoap(service, "DeletePortMapping", args);
    }

    private String getExternalIp(ServiceInfo service) throws Exception {
        HttpResponse<String> resp = sendSoap(service, "GetExternalIPAddress", Map.of());
        if (resp.statusCode() != 200) {
            return null;
        }
        Document doc = parseXml(resp.body());
        NodeList nodes = doc.getElementsByTagName("NewExternalIPAddress");
        return nodes.getLength() > 0 ? nodes.item(0).getTextContent().trim() : null;
    }

    private HttpResponse<String> sendSoap(ServiceInfo service, String action, Map<String, String> args) throws Exception {
        String xmlBody = buildSoapEnvelope(service.serviceType(), action, args);
        HttpRequest req = HttpRequest.newBuilder(service.controlUrl())
            .timeout(Duration.ofSeconds(4))
            .header("Content-Type", "text/xml; charset=\"utf-8\"")
            .header("SOAPAction", "\"" + service.serviceType() + "#" + action + "\"")
            .POST(HttpRequest.BodyPublishers.ofString(xmlBody))
            .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String buildSoapEnvelope(String serviceType, String action, Map<String, String> args) {
        StringBuilder xml = new StringBuilder(256);
        xml.append("<?xml version=\"1.0\"?>");
        xml.append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ");
        xml.append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>");
        xml.append("<u:").append(action).append(" xmlns:u=\"").append(serviceType).append("\">");
        for (Map.Entry<String, String> entry : args.entrySet()) {
            xml.append('<').append(entry.getKey()).append('>')
                .append(entry.getValue())
                .append("</").append(entry.getKey()).append('>');
        }
        xml.append("</u:").append(action).append("></s:Body></s:Envelope>");
        return xml.toString();
    }

    private static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }

    private static String childText(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        return nodes.getLength() > 0 ? nodes.item(0).getTextContent().trim() : null;
    }

    private static String findLocalIpv4() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (SocketException e) {
            SculkLink.LOGGER.debug("Failed to enumerate local IPv4 addresses: {}", e.getMessage());
        }
        return null;
    }

    public record ServiceInfo(URI controlUrl, String serviceType) {
    }

    public record Mapping(ServiceInfo service, String externalIp, int externalPort) {
    }
}
