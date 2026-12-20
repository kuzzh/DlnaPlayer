package com.kuzzh.dlna.receiver;

import android.content.Context;
import android.util.Log;

import org.w3c.dom.Document;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

final class DmrHttpServer {
    private static final String TAG = "DlnaReceiver";
    private static final String XML_CONTENT_TYPE = "text/xml; charset=\"utf-8\"";
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_BODY_BYTES = 512 * 1024;

    private static final class Service {
        final String type;
        final String label;

        Service(String type, String label) {
            this.type = type;
            this.label = label;
        }
    }

    private static final Service AVT = new Service(Upnp.AVT_SERVICE_TYPE, "AVTransport");
    private static final Service CM = new Service(Upnp.CM_SERVICE_TYPE, "ConnectionManager");
    private static final Service RC = new Service(Upnp.RC_SERVICE_TYPE, "RenderingControl");

    private static final class Request {
        String method;
        String path;
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.US));
        }
    }

    private static final class UpnpException extends Exception {
        final int code;

        UpnpException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private final Context context;
    private final DmrController controller;
    private final GenaManager genaManager;
    private final String uuid;
    private final int port;
    private final String avtScpd;
    private final String cmScpd;
    private final String rcScpd;
    private final ExecutorService clientPool = Executors.newCachedThreadPool();
    private volatile boolean running;
    private volatile ServerSocket serverSocket;
    private Thread acceptThread;

    DmrHttpServer(Context context, DmrController controller, GenaManager genaManager, String uuid, int port)
            throws IOException {
        this.context = context.getApplicationContext();
        this.controller = controller;
        this.genaManager = genaManager;
        this.uuid = uuid;
        this.port = port;
        this.avtScpd = readAsset("avtransport_scpd.xml");
        this.cmScpd = readAsset("connectionmanager_scpd.xml");
        this.rcScpd = readAsset("renderingcontrol_scpd.xml");
    }

    private String readAsset(String name) throws IOException {
        try (InputStream in = context.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = in.read(buffer)) != -1) {
                out.write(buffer, 0, count);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    void start() throws IOException {
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(port));
        serverSocket = socket;
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "dlna-http-accept");
        acceptThread.start();
        Log.i(TAG, "HTTP server listening on " + port);
    }

    void stop() {
        running = false;
        ServerSocket socket = serverSocket;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        clientPool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket client = serverSocket.accept();
                try {
                    clientPool.execute(new Runnable() {
                        @Override
                        public void run() {
                            handleClient(client);
                        }
                    });
                } catch (RejectedExecutionException e) {
                    closeQuietly(client);
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "HTTP accept failed: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(Socket client) {
        try {
            client.setSoTimeout(8000);
            client.setTcpNoDelay(true);
            InputStream input = new BufferedInputStream(client.getInputStream(), 8192);
            OutputStream output = client.getOutputStream();
            Request request = readRequest(input);
            dispatch(request, output);
        } catch (Exception e) {
            if (running) {
                Log.d(TAG, "HTTP client error: " + e.getMessage());
            }
        } finally {
            closeQuietly(client);
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (Exception ignored) {
        }
    }

    private Request readRequest(InputStream input) throws IOException {
        ByteArrayOutputStream headerBuffer = new ByteArrayOutputStream(1024);
        int b;
        while ((b = input.read()) != -1) {
            headerBuffer.write(b);
            if (headerBuffer.size() > MAX_HEADER_BYTES) {
                throw new IOException("HTTP header too large");
            }
            if (b == '\n') {
                byte[] data = headerBuffer.toByteArray();
                int size = data.length;
                if (size >= 4 && data[size - 4] == '\r' && data[size - 3] == '\n'
                        && data[size - 2] == '\r' && data[size - 1] == '\n') {
                    break;
                }
            }
        }
        byte[] headerBytes = headerBuffer.toByteArray();
        if (headerBytes.length < 4) {
            throw new IOException("Empty HTTP request");
        }
        String headerText = new String(headerBytes, 0, headerBytes.length - 4, StandardCharsets.ISO_8859_1);
        String[] lines = headerText.split("\r\n");
        if (lines.length == 0) {
            throw new IOException("Empty HTTP request line");
        }
        String[] requestLine = lines[0].split(" ");
        if (requestLine.length < 2) {
            throw new IOException("Bad request line");
        }
        Request request = new Request();
        request.method = requestLine[0].trim().toUpperCase(Locale.US);
        String target = requestLine[1].trim();
        int queryIndex = target.indexOf('?');
        request.path = queryIndex >= 0 ? target.substring(0, queryIndex) : target;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                String key = lines[i].substring(0, colon).trim().toLowerCase(Locale.US);
                String value = lines[i].substring(colon + 1).trim();
                String previous = request.headers.get(key);
                request.headers.put(key, previous == null ? value : previous + "," + value);
            }
        }
        int contentLength = 0;
        String lengthHeader = request.header("content-length");
        if (lengthHeader != null && !lengthHeader.trim().isEmpty()) {
            try {
                contentLength = Integer.parseInt(lengthHeader.trim());
            } catch (NumberFormatException e) {
                throw new IOException("Bad Content-Length");
            }
        }
        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
            throw new IOException("Request body too large");
        }
        byte[] body = new byte[contentLength];
        int offset = 0;
        while (offset < contentLength) {
            int count = input.read(body, offset, contentLength - offset);
            if (count == -1) {
                throw new IOException("Unexpected end of HTTP body");
            }
            offset += count;
        }
        request.body = body;
        return request;
    }

    private void dispatch(Request request, OutputStream output) throws IOException {
        String method = request.method;
        if ("GET".equals(method) || "HEAD".equals(method)) {
            handleGet(request, output);
        } else if ("POST".equals(method)) {
            handlePost(request, output);
        } else if ("SUBSCRIBE".equals(method)) {
            handleSubscribe(request, output);
        } else if ("UNSUBSCRIBE".equals(method)) {
            handleUnsubscribe(request, output);
        } else if ("OPTIONS".equals(method)) {
            Map<String, String> extra = new LinkedHashMap<>();
            extra.put("ALLOW", "GET, HEAD, POST, SUBSCRIBE, UNSUBSCRIBE, OPTIONS");
            send(request, output, 200, "OK", null, new byte[0], extra);
        } else {
            send(request, output, 405, "Method Not Allowed", "text/plain; charset=utf-8",
                    "Method Not Allowed".getBytes(StandardCharsets.UTF_8), null);
        }
    }

    private void handleGet(Request request, OutputStream output) throws IOException {
        String path = request.path;
        String content;
        String type = XML_CONTENT_TYPE;
        if ("/description.xml".equals(path) || "/".equals(path)) {
            content = buildDeviceDescription();
        } else if ("/AVTransport/scpd.xml".equals(path)) {
            content = avtScpd;
        } else if ("/ConnectionManager/scpd.xml".equals(path)) {
            content = cmScpd;
        } else if ("/RenderingControl/scpd.xml".equals(path)) {
            content = rcScpd;
        } else {
            // 红果会先探测自家原生直投接口；返回 404 让它按标准 DLNA 渲染器处理。
            send(request, output, 404, "Not Found", "text/plain; charset=utf-8",
                    "Not Found".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        send(request, output, 200, "OK", type, content.getBytes(StandardCharsets.UTF_8), null);
    }

    private String buildDeviceDescription() {
        String base = "http://" + NetworkUtils.getLocalIpAddress() + ":" + port;
        String name = Upnp.escapeXml(Upnp.friendlyName());
        String udn = Upnp.escapeXml(uuid);
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">\n"
                + "  <specVersion><major>1</major><minor>0</minor></specVersion>\n"
                + "  <URLBase>" + base + "/</URLBase>\n"
                + "  <device>\n"
                + "    <deviceType>" + Upnp.DEVICE_TYPE + "</deviceType>\n"
                + "    <friendlyName>" + name + "</friendlyName>\n"
                + "    <manufacturer>Local</manufacturer>\n"
                + "    <manufacturerURL>" + base + "/</manufacturerURL>\n"
                + "    <modelDescription>Generic DLNA MediaRenderer</modelDescription>\n"
                + "    <modelName>DlnaReceiver</modelName>\n"
                + "    <modelNumber>1.0</modelNumber>\n"
                + "    <modelURL>" + base + "/</modelURL>\n"
                + "    <serialNumber>dlna-receiver</serialNumber>\n"
                + "    <UDN>" + udn + "</UDN>\n"
                + "    <dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>\n"
                + "    <serviceList>\n"
                + serviceXml("urn:schemas-upnp-org:service:AVTransport:1", "urn:upnp-org:serviceId:AVTransport",
                "AVTransport/scpd.xml", "AVTransport/control", "AVTransport/event")
                + serviceXml("urn:schemas-upnp-org:service:ConnectionManager:1", "urn:upnp-org:serviceId:ConnectionManager",
                "ConnectionManager/scpd.xml", "ConnectionManager/control", "ConnectionManager/event")
                + serviceXml("urn:schemas-upnp-org:service:RenderingControl:1", "urn:upnp-org:serviceId:RenderingControl",
                "RenderingControl/scpd.xml", "RenderingControl/control", "RenderingControl/event")
                + "    </serviceList>\n"
                + "  </device>\n"
                + "</root>\n";
    }

    private static String serviceXml(String type, String id, String scpd, String control, String event) {
        return "      <service><serviceType>" + type + "</serviceType><serviceId>" + id + "</serviceId>"
                + "<SCPDURL>" + scpd + "</SCPDURL><controlURL>" + control + "</controlURL>"
                + "<eventSubURL>" + event + "</eventSubURL></service>\n";
    }

    private Service serviceFromPath(String path) {
        if (path.startsWith("/AVTransport/")) {
            return AVT;
        }
        if (path.startsWith("/ConnectionManager/")) {
            return CM;
        }
        if (path.startsWith("/RenderingControl/")) {
            return RC;
        }
        return null;
    }

    private void handlePost(Request request, OutputStream output) throws IOException {
        Service service = serviceFromPath(request.path);
        if (service == null || !request.path.endsWith("/control")) {
            send(request, output, 404, "Not Found", "text/plain; charset=utf-8",
                    "Not Found".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        String action = actionFromHeader(request.header("soapaction"));
        String bodyText = new String(request.body, StandardCharsets.UTF_8);
        try {
            Document document = parseXml(bodyText);
            if (action == null || action.isEmpty()) {
                action = actionFromSoapBody(document);
            }
            if (action == null || !action.matches("[A-Za-z][A-Za-z0-9_]*")) {
                throw new UpnpException(401, "Invalid Action");
            }
            String response = handleSoap(service, action, document);
            send(request, output, 200, "OK", XML_CONTENT_TYPE, response.getBytes(StandardCharsets.UTF_8), null);
        } catch (UpnpException e) {
            Log.w(TAG, service.label + " " + action + " failed: " + e.code + " " + e.getMessage());
            byte[] fault = buildSoapFault(e.code, e.getMessage()).getBytes(StandardCharsets.UTF_8);
            send(request, output, 500, "Internal Server Error", XML_CONTENT_TYPE, fault, null);
        } catch (Exception e) {
            Log.w(TAG, service.label + " " + action + " error: " + e.getMessage());
            byte[] fault = buildSoapFault(501, "Action Failed").getBytes(StandardCharsets.UTF_8);
            send(request, output, 500, "Internal Server Error", XML_CONTENT_TYPE, fault, null);
        }
    }

    private static String actionFromHeader(String header) {
        if (header == null) {
            return null;
        }
        String value = header.trim();
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
            value = value.substring(1, value.length() - 1);
        }
        int hash = value.lastIndexOf('#');
        return hash >= 0 ? value.substring(hash + 1).trim() : value;
    }

    private static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setExpandEntityReferences(false);
        try {
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        } catch (Exception ignored) {
        }
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new InputSource(new StringReader(xml)));
    }

    private static String actionFromSoapBody(Document document) {
        NodeList bodies = document.getElementsByTagNameNS("*", "Body");
        if (bodies.getLength() == 0) {
            return null;
        }
        org.w3c.dom.Node body = bodies.item(0);
        for (org.w3c.dom.Node node = body.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE) {
                String local = node.getLocalName();
                return local != null ? local : node.getNodeName();
            }
        }
        return null;
    }

    private static String text(Document document, String localName) {
        NodeList nodes = document.getElementsByTagNameNS("*", localName);
        if (nodes.getLength() == 0) {
            return null;
        }
        String value = nodes.item(0).getTextContent();
        return value == null ? null : value.trim();
    }

    private static String envelope(String bodyInner) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body>" + bodyInner + "</s:Body></s:Envelope>";
    }

    private static String actionResponse(Service service, String action, String inner) {
        String safeAction = action.matches("[A-Za-z][A-Za-z0-9_]*") ? action : "UnknownAction";
        String safeInner = inner == null ? "" : inner;
        return envelope("<u:" + safeAction + "Response xmlns:u=\"" + service.type + "\">" + safeInner
                + "</u:" + safeAction + "Response>");
    }

    private static String buildSoapFault(int code, String description) {
        return envelope("<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>"
                + "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>" + code
                + "</errorCode><errorDescription>" + Upnp.escapeXml(description == null ? "" : description)
                + "</errorDescription></UPnPError></detail></s:Fault>");
    }

    private static String element(String name, String value) {
        return "<" + name + ">" + Upnp.escapeXml(value == null ? "" : value) + "</" + name + ">";
    }

    private String handleSoap(Service service, String action, Document document) throws Exception {
        try {
            if (service == AVT) {
                return handleAvTransport(action, document);
            }
            if (service == CM) {
                return handleConnectionManager(action, document);
            }
            if (service == RC) {
                return handleRenderingControl(action, document);
            }
            throw new UpnpException(401, "Invalid Action");
        } catch (UpnpException e) {
            throw e;
        } catch (IllegalStateException e) {
            throw new UpnpException(701, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new UpnpException(402, e.getMessage());
        } catch (Exception e) {
            throw new UpnpException(501, e.getMessage());
        }
    }

    private String handleAvTransport(String action, Document document) throws Exception {
        if ("SetAVTransportURI".equals(action)) {
            String uri = text(document, "CurrentURI");
            if (uri == null || uri.trim().isEmpty()) {
                throw new UpnpException(402, "CurrentURI is empty");
            }
            String metadata = text(document, "CurrentURIMetaData");
            controller.setAvTransportUri(uri.trim(), metadata == null ? "" : metadata);
            Log.i(TAG, "SetAVTransportURI: " + uri.trim());
            return actionResponse(AVT, action, "");
        }
        if ("Play".equals(action)) {
            float speed = 1.0f;
            String speedText = text(document, "Speed");
            if (speedText != null && !speedText.isEmpty()) {
                try {
                    speed = Float.parseFloat(speedText);
                } catch (NumberFormatException e) {
                    throw new UpnpException(402, "Invalid Speed");
                }
            }
            controller.play(speed);
            Log.i(TAG, "Play speed=" + speed);
            return actionResponse(AVT, action, "");
        }
        if ("Pause".equals(action)) {
            controller.pause();
            Log.i(TAG, "Pause");
            return actionResponse(AVT, action, "");
        }
        if ("Stop".equals(action)) {
            controller.stop();
            Log.i(TAG, "Stop");
            return actionResponse(AVT, action, "");
        }
        if ("Seek".equals(action)) {
            String unit = text(document, "Unit");
            String target = text(document, "Target");
            if (target == null) {
                throw new UpnpException(402, "Invalid Target");
            }
            long positionMs;
            if ("TRACK_NR".equalsIgnoreCase(unit)) {
                positionMs = 0L;
            } else {
                positionMs = Upnp.parseTimeMs(target);
                if (positionMs < 0L) {
                    throw new UpnpException(402, "Invalid Target");
                }
            }
            controller.seek(positionMs);
            return actionResponse(AVT, action, "");
        }
        if ("GetTransportInfo".equals(action)) {
            DmrController.Snapshot s = controller.getSnapshot();
            return actionResponse(AVT, action,
                    element("CurrentTransportState", s.transportState)
                    + element("CurrentTransportStatus", "OK")
                    + element("CurrentSpeed", s.speed));
        }
        if ("GetPositionInfo".equals(action)) {
            DmrController.Snapshot s = controller.getSnapshot();
            boolean hasMedia = !s.uri.isEmpty();
            return actionResponse(AVT, action,
                    element("Track", hasMedia ? "1" : "0")
                    + element("TrackDuration", s.duration)
                    + element("TrackMetaData", s.metadata)
                    + element("TrackURI", s.uri)
                    + element("RelTime", s.relTime)
                    + element("AbsTime", s.relTime)
                    + element("RelCount", "2147483647")
                    + element("AbsCount", "2147483647"));
        }
        if ("GetMediaInfo".equals(action)) {
            DmrController.Snapshot s = controller.getSnapshot();
            boolean hasMedia = !s.uri.isEmpty();
            return actionResponse(AVT, action,
                    element("NrTracks", hasMedia ? "1" : "0")
                    + element("MediaDuration", s.duration)
                    + element("CurrentURI", s.uri)
                    + element("CurrentURIMetaData", s.metadata)
                    + element("NextURI", "")
                    + element("NextURIMetaData", "")
                    + element("PlayMedium", "NETWORK")
                    + element("RecordMedium", "NOT_IMPLEMENTED")
                    + element("WriteStatus", "NOT_IMPLEMENTED"));
        }
        if ("GetCurrentTransportActions".equals(action)) {
            DmrController.Snapshot s = controller.getSnapshot();
            String actions = s.uri.isEmpty() ? "" : "Play,Pause,Stop,Seek";
            return actionResponse(AVT, action, element("Actions", actions));
        }
        if ("GetDeviceCapabilities".equals(action)) {
            return actionResponse(AVT, action,
                    element("PlayMedia", "NETWORK")
                    + element("RecMedia", "NOT_IMPLEMENTED")
                    + element("RecQualityModes", "NOT_IMPLEMENTED"));
        }
        if ("GetTransportSettings".equals(action)) {
            return actionResponse(AVT, action,
                    element("PlayMode", "NORMAL")
                    + element("RecQualityMode", "NOT_IMPLEMENTED"));
        }
        if ("SetPlayMode".equals(action) || "Next".equals(action) || "Previous".equals(action)) {
            return actionResponse(AVT, action, "");
        }
        return actionResponse(AVT, action, "");
    }

    private String handleConnectionManager(String action, Document document) throws Exception {
        if ("GetProtocolInfo".equals(action)) {
            return actionResponse(CM, action,
                    element("Source", "") + element("Sink", Upnp.SINK_PROTOCOL_INFO));
        }
        if ("GetCurrentConnectionIDs".equals(action)) {
            return actionResponse(CM, action, element("ConnectionIDs", "0"));
        }
        if ("GetCurrentConnectionInfo".equals(action)) {
            return actionResponse(CM, action,
                    element("RcsID", "0")
                    + element("AVTransportID", "0")
                    + element("ProtocolInfo", "http-get:*:*:*")
                    + element("PeerConnectionManager", "")
                    + element("PeerConnectionID", "-1")
                    + element("Direction", "Input")
                    + element("Status", "OK"));
        }
        return actionResponse(CM, action, "");
    }

    private String handleRenderingControl(String action, Document document) throws Exception {
        if ("GetVolume".equals(action)) {
            DmrController.Snapshot s = controller.getSnapshot();
            return actionResponse(RC, action, element("CurrentVolume", String.valueOf(s.volume)));
        }
        if ("SetVolume".equals(action)) {
            String value = text(document, "DesiredVolume");
            int volume;
            try {
                volume = Integer.parseInt(value == null ? "" : value.trim());
            } catch (NumberFormatException e) {
                throw new UpnpException(402, "Invalid DesiredVolume");
            }
            controller.setVolume(Math.max(0, Math.min(100, volume)));
            return actionResponse(RC, action, "");
        }
        if ("GetMute".equals(action)) {
            DmrController.Snapshot s = controller.getSnapshot();
            return actionResponse(RC, action, element("CurrentMute", s.muted ? "1" : "0"));
        }
        if ("SetMute".equals(action)) {
            String value = text(document, "DesiredMute");
            boolean mute = value != null && ("1".equals(value.trim()) || "true".equalsIgnoreCase(value.trim()));
            controller.setMute(mute);
            return actionResponse(RC, action, "");
        }
        if ("ListPresets".equals(action)) {
            return actionResponse(RC, action, element("CurrentPresetNameList", "FactoryDefaults"));
        }
        if ("SelectPreset".equals(action)) {
            return actionResponse(RC, action, "");
        }
        return actionResponse(RC, action, "");
    }

    private void handleSubscribe(Request request, OutputStream output) throws IOException {
        Service service = serviceFromPath(request.path);
        if (service == null || !request.path.endsWith("/event")) {
            send(request, output, 404, "Not Found", "text/plain; charset=utf-8",
                    "Not Found".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        String sid = genaManager.subscribe(service.type, request.header("callback"),
                request.header("timeout"), request.header("sid"));
        if (sid == null) {
            send(request, output, 412, "Precondition Failed", "text/plain; charset=utf-8",
                    "Subscription failed".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("SID", sid);
        extra.put("TIMEOUT", "Second-1800");
        send(request, output, 200, "OK", null, new byte[0], extra);
    }

    private void handleUnsubscribe(Request request, OutputStream output) throws IOException {
        Service service = serviceFromPath(request.path);
        if (service == null || !request.path.endsWith("/event")) {
            send(request, output, 404, "Not Found", "text/plain; charset=utf-8",
                    "Not Found".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        boolean removed = genaManager.unsubscribe(request.header("sid"));
        send(request, output, removed ? 200 : 412, removed ? "OK" : "Precondition Failed", null,
                new byte[0], null);
    }

    private void send(Request request, OutputStream output, int code, String reason, String contentType,
                      byte[] body, Map<String, String> extra) throws IOException {
        byte[] payload = body == null ? new byte[0] : body;
        StringBuilder head = new StringBuilder(256);
        head.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        head.append("DATE: ").append(Upnp.httpDate()).append("\r\n");
        head.append("SERVER: ").append(Upnp.SERVER).append("\r\n");
        head.append("EXT:\r\n");
        if (contentType != null) {
            head.append("CONTENT-TYPE: ").append(contentType).append("\r\n");
        }
        head.append("CONTENT-LENGTH: ").append(payload.length).append("\r\n");
        head.append("CONNECTION: close\r\n");
        if (extra != null) {
            for (Map.Entry<String, String> entry : extra.entrySet()) {
                head.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
            }
        }
        head.append("\r\n");
        output.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!"HEAD".equals(request.method) && payload.length > 0) {
            output.write(payload);
        }
        output.flush();
    }
}
