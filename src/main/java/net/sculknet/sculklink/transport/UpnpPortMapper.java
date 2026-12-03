package net.sculknet.sculklink.transport;

import net.sculknet.sculklink.SculkLink;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Enumeration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class UpnpPortMapper {
    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final String MSEARCH =
        "M-SEARCH * HTTP/1.1\r\n" +
        "HOST: 239.255.255.250:1900\r\n" +
        "MAN: \"ssdp:discover\"\r\n" +
        "MX: 2\r\n" +
        "ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n";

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
            boolean mapped = addPortMapping(service, localIp, localPort, localPort);
            if (!mapped) {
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
                SculkLink.LOGGER.debug("Failed to remove UPnP port mapping", e);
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
            Matcher matcher = Pattern.compile("(?im)^LOCATION:\\s*(.+)$").matcher(response);
            if (matcher.find()) {
                return matcher.group(1).trim();
            }
        } catch (Exception ignored) {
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
        String xml = resp.body();
        String[] serviceTypes = {
            "urn:schemas-upnp-org:service:WANIPConnection:1",
            "urn:schemas-upnp-org:service:WANPPPConnection:1",
            "urn:schemas-upnp-org:service:WANIPConnection:2"
        };
        URI baseUri = URI.create(locationUrl);
        for (String type : serviceTypes) {
            int idx = xml.indexOf(type);
            if (idx < 0) {
                continue;
            }
            int endIdx = xml.indexOf("</service>", idx);
            if (endIdx < 0) {
                continue;
            }
            String block = xml.substring(idx, endIdx);
            Matcher m = Pattern.compile("<controlURL>([^<]+)</controlURL>", Pattern.CASE_INSENSITIVE).matcher(block);
            if (m.find()) {
                URI resolved = baseUri.resolve(m.group(1).trim());
                return new ServiceInfo(resolved, type);
            }
        }
        return null;
    }

    private boolean addPortMapping(ServiceInfo service, String internalClient, int internalPort, int externalPort) throws Exception {
        String body =
            "<?xml version=\"1.0\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:AddPortMapping xmlns:u=\"" + service.serviceType() + "\">" +
            "<NewRemoteHost></NewRemoteHost>" +
            "<NewExternalPort>" + externalPort + "</NewExternalPort>" +
            "<NewProtocol>TCP</NewProtocol>" +
            "<NewInternalPort>" + internalPort + "</NewInternalPort>" +
            "<NewInternalClient>" + internalClient + "</NewInternalClient>" +
            "<NewEnabled>1</NewEnabled>" +
            "<NewPortMappingDescription>SculkLink</NewPortMappingDescription>" +
            "<NewLeaseDuration>0</NewLeaseDuration>" +
            "</u:AddPortMapping>" +
            "</s:Body>" +
            "</s:Envelope>";
        HttpResponse<String> resp = sendSoap(service, "AddPortMapping", body);
        return resp.statusCode() >= 200 && resp.statusCode() < 300;
    }

    private void deletePortMapping(ServiceInfo service, int externalPort) throws Exception {
        String body =
            "<?xml version=\"1.0\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:DeletePortMapping xmlns:u=\"" + service.serviceType() + "\">" +
            "<NewRemoteHost></NewRemoteHost>" +
            "<NewExternalPort>" + externalPort + "</NewExternalPort>" +
            "<NewProtocol>TCP</NewProtocol>" +
            "</u:DeletePortMapping>" +
            "</s:Body>" +
            "</s:Envelope>";
        sendSoap(service, "DeletePortMapping", body);
    }

    private String getExternalIp(ServiceInfo service) throws Exception {
        String body =
            "<?xml version=\"1.0\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:GetExternalIPAddress xmlns:u=\"" + service.serviceType() + "\"/>" +
            "</s:Body>" +
            "</s:Envelope>";
        HttpResponse<String> resp = sendSoap(service, "GetExternalIPAddress", body);
        if (resp.statusCode() != 200) {
            return null;
        }
        Matcher m = Pattern.compile("<NewExternalIPAddress>([^<]+)</NewExternalIPAddress>", Pattern.CASE_INSENSITIVE).matcher(resp.body());
        return m.find() ? m.group(1).trim() : null;
    }

    private HttpResponse<String> sendSoap(ServiceInfo service, String action, String xmlBody) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(service.controlUrl())
            .timeout(Duration.ofSeconds(4))
            .header("Content-Type", "text/xml; charset=\"utf-8\"")
            .header("SOAPAction", "\"" + service.serviceType() + "#" + action + "\"")
            .POST(HttpRequest.BodyPublishers.ofString(xmlBody))
            .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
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
        } catch (Exception ignored) {
        }
        return null;
    }

    public record ServiceInfo(URI controlUrl, String serviceType) {
    }

    public record Mapping(ServiceInfo service, String externalIp, int externalPort) {
    }
}
