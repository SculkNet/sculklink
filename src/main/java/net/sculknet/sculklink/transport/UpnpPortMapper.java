package net.sculknet.sculklink.transport;

import net.sculknet.sculklink.SculkLink;
import net.sculknet.sculklink.signaling.BoundedBodies;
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
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * All calls must come from one thread. Replies count only from a private address on a local
 * subnet, and on Linux only from the default gateway.
 */
public final class UpnpPortMapper {
    /** Renew each mapping well before this lease ends. */
    public static final long LEASE_SECONDS = 3600;

    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final int SSDP_WAIT_MS = 2000;
    private static final int MAX_SSDP_REPLIES = 16;
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(4);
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

    // No proxy and no redirects: requests go only to the checked gateway address.
    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(REQUEST_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .proxy(HttpClient.Builder.NO_PROXY)
        .build();
    private Mapping activeMapping;

    public void mapTcpPort(int localPort) {
        unmapActive();
        try {
            Gateway gateway = discoverGateway();
            if (gateway == null) {
                SculkLink.LOGGER.info("UPnP gateway not found on local network");
                return;
            }
            ServiceInfo service = fetchControlService(gateway);
            if (service == null) {
                SculkLink.LOGGER.info("UPnP WANIPConnection/WANPPPConnection service not found");
                return;
            }
            Mapping mapping = new Mapping(service, gateway.localAddress(), localPort);
            if (!addPortMapping(mapping)) {
                SculkLink.LOGGER.info("The router did not accept a UPnP mapping with a lease");
                return;
            }
            // Record the mapping first, so every later path can remove it.
            activeMapping = mapping;
            String externalIp = getExternalIp(service);
            if (externalIp == null || externalIp.isBlank()) {
                unmapActive();
                return;
            }
            SculkLink.LOGGER.info("UPnP mapped port {}", localPort);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            unmapActive();
        } catch (Exception e) {
            SculkLink.LOGGER.info("UPnP port mapping unavailable: {}", e.getMessage());
            unmapActive();
        }
    }

    public void renewActive() {
        Mapping mapping = activeMapping;
        if (mapping == null) {
            return;
        }
        try {
            if (!addPortMapping(mapping)) {
                SculkLink.LOGGER.warn("The router did not renew the UPnP port mapping");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            SculkLink.LOGGER.warn("Could not renew the UPnP port mapping: {}", e.getMessage());
        }
    }

    public void unmapActive() {
        Mapping mapping = activeMapping;
        activeMapping = null;
        if (mapping == null) {
            return;
        }
        try {
            Map<String, String> args = new LinkedHashMap<>();
            args.put("NewRemoteHost", "");
            args.put("NewExternalPort", String.valueOf(mapping.port()));
            args.put("NewProtocol", "TCP");
            sendSoap(mapping.service(), "DeletePortMapping", args);
            SculkLink.LOGGER.info("Removed UPnP port mapping for port {}", mapping.port());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            SculkLink.LOGGER.debug("Failed to remove UPnP port mapping: {}", e.getMessage());
        }
    }

    private Gateway discoverGateway() {
        try (DatagramSocket socket = new DatagramSocket()) {
            byte[] data = MSEARCH.getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(data, data.length, InetAddress.getByName(SSDP_ADDR), SSDP_PORT));

            InetAddress defaultGateway = linuxDefaultGateway();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SSDP_WAIT_MS);
            byte[] buf = new byte[4096];
            for (int reply = 0; reply < MAX_SSDP_REPLIES; reply++) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) {
                    break;
                }
                socket.setSoTimeout((int) remaining);
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                InetAddress sender = packet.getAddress();
                if (!(sender instanceof Inet4Address) || !sender.isSiteLocalAddress()
                    || (defaultGateway != null && !defaultGateway.equals(sender))) {
                    continue;
                }
                String localAddress = localAddressOnSubnetOf(sender);
                if (localAddress == null) {
                    continue;
                }
                String response = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                for (String line : response.split("\\r?\\n")) {
                    if (line.regionMatches(true, 0, "LOCATION:", 0, "LOCATION:".length())) {
                        URI location = gatewayUri(line.substring("LOCATION:".length()).trim(), sender.getHostAddress());
                        if (location != null) {
                            return new Gateway(sender.getHostAddress(), localAddress, location);
                        }
                    }
                }
            }
        } catch (SocketTimeoutException e) {
            SculkLink.LOGGER.debug("SSDP gateway discovery found no usable reply");
        } catch (IOException e) {
            SculkLink.LOGGER.debug("SSDP gateway discovery failed: {}", e.getMessage());
        }
        return null;
    }

    // Only plain HTTP to the gateway's literal address, never to a host name or another device.
    private static URI gatewayUri(String text, String gatewayAddress) {
        try {
            return checkGatewayUri(URI.create(text), gatewayAddress);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static URI checkGatewayUri(URI uri, String gatewayAddress) {
        boolean valid = "http".equalsIgnoreCase(uri.getScheme())
            && uri.getRawUserInfo() == null
            && gatewayAddress.equals(uri.getHost());
        return valid ? uri : null;
    }

    private static InetAddress linuxDefaultGateway() {
        Path routes = Path.of("/proc/net/route");
        if (!Files.isReadable(routes)) {
            return null;
        }
        try {
            for (String line : Files.readAllLines(routes)) {
                String[] fields = line.trim().split("\\s+");
                if (fields.length > 2 && "00000000".equals(fields[1]) && !"00000000".equals(fields[2])) {
                    // The route table holds the address in host byte order.
                    int value = Integer.reverseBytes(Integer.parseUnsignedInt(fields[2], 16));
                    return InetAddress.getByAddress(new byte[]{
                        (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value});
                }
            }
        } catch (IOException | NumberFormatException e) {
            SculkLink.LOGGER.debug("Could not read the route table: {}", e.getMessage());
        }
        return null;
    }

    private static String localAddressOnSubnetOf(InetAddress target) throws SocketException {
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces.hasMoreElements()) {
            NetworkInterface network = interfaces.nextElement();
            if (!network.isUp() || network.isLoopback()) {
                continue;
            }
            for (InterfaceAddress address : network.getInterfaceAddresses()) {
                InetAddress local = address.getAddress();
                if (local instanceof Inet4Address && !local.equals(target)
                    && sameSubnet(local.getAddress(), target.getAddress(), address.getNetworkPrefixLength())) {
                    return local.getHostAddress();
                }
            }
        }
        return null;
    }

    private static boolean sameSubnet(byte[] first, byte[] second, int prefixLength) {
        if (prefixLength <= 0 || prefixLength > 32) {
            return false;
        }
        for (int bit = 0; bit < prefixLength; bit++) {
            int mask = 0x80 >>> (bit % 8);
            if ((first[bit / 8] & mask) != (second[bit / 8] & mask)) {
                return false;
            }
        }
        return true;
    }

    private ServiceInfo fetchControlService(Gateway gateway) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(gateway.location())
            .timeout(REQUEST_TIMEOUT)
            .GET()
            .build();
        HttpResponse<String> response = send(request);
        if (response.statusCode() != 200) {
            return null;
        }
        Document doc = parseXml(response.body());
        NodeList services = doc.getElementsByTagName("service");
        for (String wantedType : SUPPORTED_SERVICES) {
            for (int i = 0; i < services.getLength(); i++) {
                if (!(services.item(i) instanceof Element serviceEl)) {
                    continue;
                }
                if (!wantedType.equals(childText(serviceEl, "serviceType"))) {
                    continue;
                }
                String controlUrl = childText(serviceEl, "controlURL");
                if (controlUrl == null || controlUrl.isBlank()) {
                    continue;
                }
                URI resolved = checkGatewayUri(gateway.location().resolve(controlUrl.trim()), gateway.address());
                if (resolved != null) {
                    return new ServiceInfo(resolved, wantedType);
                }
            }
        }
        return null;
    }

    private boolean addPortMapping(Mapping mapping) throws Exception {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("NewRemoteHost", "");
        args.put("NewExternalPort", String.valueOf(mapping.port()));
        args.put("NewProtocol", "TCP");
        args.put("NewInternalPort", String.valueOf(mapping.port()));
        args.put("NewInternalClient", mapping.localAddress());
        args.put("NewEnabled", "1");
        args.put("NewPortMappingDescription", "SculkLink");
        args.put("NewLeaseDuration", String.valueOf(LEASE_SECONDS));
        HttpResponse<String> response = sendSoap(mapping.service(), "AddPortMapping", args);
        return response.statusCode() >= 200 && response.statusCode() < 300;
    }

    private String getExternalIp(ServiceInfo service) throws Exception {
        HttpResponse<String> response = sendSoap(service, "GetExternalIPAddress", Map.of());
        if (response.statusCode() != 200) {
            return null;
        }
        Document doc = parseXml(response.body());
        NodeList nodes = doc.getElementsByTagName("NewExternalIPAddress");
        return nodes.getLength() > 0 ? nodes.item(0).getTextContent().trim() : null;
    }

    private HttpResponse<String> sendSoap(ServiceInfo service, String action, Map<String, String> args)
        throws InterruptedException, ExecutionException, TimeoutException {
        String xmlBody = buildSoapEnvelope(service.serviceType(), action, args);
        HttpRequest request = HttpRequest.newBuilder(service.controlUrl())
            .timeout(REQUEST_TIMEOUT)
            .header("Content-Type", "text/xml; charset=\"utf-8\"")
            .header("SOAPAction", "\"" + service.serviceType() + "#" + action + "\"")
            .POST(HttpRequest.BodyPublishers.ofString(xmlBody))
            .build();
        return send(request);
    }

    // The time limit also covers a body that arrives slowly.
    private HttpResponse<String> send(HttpRequest request)
        throws InterruptedException, ExecutionException, TimeoutException {
        CompletableFuture<HttpResponse<String>> response =
            httpClient.sendAsync(request, BoundedBodies.ofString(MAX_BODY_BYTES));
        try {
            return response.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            response.cancel(true);
        }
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

    private record Gateway(String address, String localAddress, URI location) {
    }

    private record ServiceInfo(URI controlUrl, String serviceType) {
    }

    private record Mapping(ServiceInfo service, String localAddress, int port) {
    }
}
