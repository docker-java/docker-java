package com.github.dockerjava.guardrails;

import org.newsclub.net.unix.AFUNIXServerSocket;
import org.newsclub.net.unix.AFUNIXSocket;
import org.newsclub.net.unix.AFUNIXSocketAddress;

import javax.net.ssl.SSLServerSocket;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A minimal HTTP server that speaks over TCP, TLS or a Unix socket, for behaviour that a real daemon shows only now and then.
 */
final class FakeDaemon implements Closeable {

    enum Endpoint {
        TCP, UNIX, TLS;

        /**
         * @return those that work here, not all transports support Unix sockets on Windows
         */
        static Set<Endpoint> available() {
            if (System.getProperty("os.name").startsWith("Windows") || !AFUNIXSocket.isSupported()) {
                return EnumSet.of(TCP, TLS);
            }
            return EnumSet.allOf(Endpoint.class);
        }
    }

    interface Handler {
        /**
         * @return whether the connection stays open for another request
         */
        boolean handle(Request request, InputStream in, OutputStream out) throws IOException;
    }

    static final class Request {
        String method;
        String target;
        final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        byte[] body = new byte[0];

        String header(String name) {
            return headers.containsKey(name) ? headers.get(name).get(0) : null;
        }
    }

    /** How many seconds a test waits for something that should happen. */
    volatile int patience = 60;

    final List<Request> requests = new CopyOnWriteArrayList<>();

    private final ServerSocket server;
    private final URI uri;
    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private final AtomicInteger acceptedConnections = new AtomicInteger();
    private final Handler handler;

    FakeDaemon(Endpoint endpoint, Handler handler) throws IOException {
        this.handler = handler;
        if (endpoint == Endpoint.UNIX) {
            // The path of a socket has to be short, and Jersey does not support special characters in it.
            Path parent = Files.isDirectory(Paths.get("/tmp")) ? Paths.get("/tmp") : Paths.get(System.getProperty("java.io.tmpdir"));
            File directory = Files.createTempDirectory(parent, "daemon").toFile();
            File file = new File(directory, "d.sock");
            server = AFUNIXServerSocket.newInstance();
            server.bind(new AFUNIXSocketAddress(file), 50);
            uri = URI.create("unix://" + file.toURI().getRawPath());
            file.deleteOnExit();
            directory.deleteOnExit();
        } else {
            if (endpoint == Endpoint.TLS) {
                server = Certificates.SSL_CONFIG.getSSLContext().getServerSocketFactory().createServerSocket();
                ((SSLServerSocket) server).setNeedClientAuth(true);
            } else {
                server = new ServerSocket();
            }
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            uri = URI.create("tcp://127.0.0.1:" + server.getLocalPort());
        }
        Thread acceptor = new Thread(this::accept, "fake-daemon");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    URI uri() {
        return uri;
    }

    /**
     * @return how many connections there were in total
     */
    int acceptedConnections() {
        return acceptedConnections.get();
    }

    int openConnections() {
        return connections.size();
    }

    private void accept() {
        while (true) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                return;
            }
            connections.add(socket);
            acceptedConnections.incrementAndGet();
            if (server.isClosed()) {
                // Maybe too late for close() to see this connection.
                close(socket);
                return;
            }
            Thread thread = new Thread(() -> serve(socket), "fake-daemon-connection");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private void serve(Socket socket) {
        try {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            boolean keepOpen = true;
            while (keepOpen) {
                Request request = read(in);
                if (request == null) {
                    break;
                }
                requests.add(request);
                keepOpen = handler.handle(request, in, out);
                out.flush();
            }
        } catch (IOException e) {
            // The client went away.
        } finally {
            close(socket);
        }
    }

    private void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // Nothing left to close.
        }
        // Last, because the tests rely on it being closed.
        connections.remove(socket);
    }

    private static Request read(InputStream in) throws IOException {
        String line = readLine(in);
        if (line == null) {
            return null;
        }
        Request request = new Request();
        request.method = line.split(" ")[0];
        request.target = line.split(" ")[1];
        while (!(line = readLine(in)).isEmpty()) {
            String[] header = line.split(":", 2);
            request.headers.computeIfAbsent(header[0].trim(), it -> new ArrayList<>()).add(header[1].trim());
        }
        if (request.header("Content-Length") != null) {
            request.body = readFully(in, Integer.parseInt(request.header("Content-Length")));
        } else if ("chunked".equalsIgnoreCase(request.header("Transfer-Encoding"))) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            int size;
            while ((size = Integer.parseInt(readLine(in).split(";")[0].trim(), 16)) > 0) {
                body.write(readFully(in, size));
                readLine(in);
            }
            readLine(in);
            request.body = body.toByteArray();
        }
        return request;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int next;
        while ((next = in.read()) != '\n') {
            if (next < 0) {
                return null;
            }
            if (next != '\r') {
                line.write(next);
            }
        }
        return new String(line.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static byte[] readFully(InputStream in, int size) throws IOException {
        byte[] result = new byte[size];
        int offset = 0;
        while (offset < size) {
            int read = in.read(result, offset, size - offset);
            if (read < 0) {
                throw new EOFException();
            }
            offset += read;
        }
        return result;
    }

    static void respond(OutputStream out, int status, String contentType, byte[] body, String... headers) throws IOException {
        StringBuilder head = new StringBuilder("HTTP/1.1 " + status + " Whatever\r\nContent-Type: " + contentType
            + "\r\nContent-Length: " + body.length + "\r\n");
        for (String header : headers) {
            head.append(header).append("\r\n");
        }
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        response.write(head.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
        response.write(body);
        out.write(response.toByteArray());
        out.flush();
    }

    static byte[] frame(int stream, byte[] payload) {
        byte[] frame = new byte[8 + payload.length];
        frame[0] = (byte) stream;
        for (int i = 0; i < 4; i++) {
            frame[4 + i] = (byte) (payload.length >>> (24 - 8 * i));
        }
        System.arraycopy(payload, 0, frame, 8, payload.length);
        return frame;
    }

    @Override
    public void close() throws IOException {
        server.close();
        for (Socket connection : connections) {
            connection.close();
        }
    }
}
