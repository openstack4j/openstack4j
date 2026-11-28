package org.openstack4j.connectors.okhttp;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.openstack4j.core.transport.HttpMethod;
import org.openstack4j.core.transport.HttpRequest;
import org.openstack4j.core.transport.internal.HttpLoggingFilter;
import org.openstack4j.model.common.Payloads;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * A stream entity is sent as it is read rather than read into memory first.
 */
public class HttpCommandTest {
    private static final byte[] CONTENT = "the content of the object".getBytes(StandardCharsets.UTF_8);

    private MockWebServer server;

    @BeforeMethod
    public void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterMethod
    public void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    public void testStreamOfUnknownLengthIsSentChunked() throws Exception {
        RecordedRequest recorded = put(new ByteArrayInputStream(CONTENT), null);

        assertEquals(recorded.getHeader("Transfer-Encoding"), "chunked");
        assertNull(recorded.getHeader("Content-Length"));
        assertEquals(recorded.getBody().readByteArray(), CONTENT);
    }

    @Test
    public void testStreamOfKnownLengthIsSentWithIt() throws Exception {
        RecordedRequest recorded = put(new ByteArrayInputStream(CONTENT), (long) CONTENT.length);

        assertEquals(recorded.getHeader("Content-Length"), Integer.toString(CONTENT.length));
        assertNull(recorded.getHeader("Transfer-Encoding"));
        assertEquals(recorded.getBody().readByteArray(), CONTENT);
    }

    @Test
    public void testStreamLargerThanAnArrayIsSent() throws Exception {
        // More than any byte[] can hold, so it can only be sent as it is read.  MockWebServer cannot receive a body
        // this long, so a server that counts the bytes receives it.
        final long length = Integer.MAX_VALUE + 1024L;
        final AtomicLong received = new AtomicLong();
        HttpServer counting = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        counting.createContext("/", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                byte[] buffer = new byte[64 * 1024];
                InputStream in = exchange.getRequestBody();
                int n;
                while ((n = in.read(buffer)) != -1) {
                    received.addAndGet(n);
                }
                exchange.sendResponseHeaders(201, -1);
                exchange.close();
            }
        });
        counting.start();
        try {
            HttpRequest<Void> request = HttpRequest.builder(Void.class)
                    .endpoint("http://127.0.0.1:" + counting.getAddress().getPort())
                    .path("/container/object")
                    .method(HttpMethod.PUT)
                    .entity(Payloads.create(new GeneratedInputStream(length)))
                    .contentType("application/octet-stream")
                    .header("Content-Length", length)
                    .build();
            try (Response response = HttpCommand.create(request).execute()) {
                assertEquals(response.code(), 201);
            }
        } finally {
            counting.stop(0);
        }

        assertEquals(received.get(), length);
    }

    @Test
    public void testStreamIsSentWhileLogging() throws Exception {
        HttpLoggingFilter.toggleLogging(true);
        try {
            RecordedRequest recorded = put(new ByteArrayInputStream(CONTENT), null);

            assertEquals(recorded.getHeader("Content-Length"), Integer.toString(CONTENT.length));
            assertEquals(recorded.getBody().readByteArray(), CONTENT);
        } finally {
            HttpLoggingFilter.toggleLogging(false);
        }
    }

    private RecordedRequest put(InputStream content, Long contentLength) throws Exception {
        server.enqueue(new MockResponse().setResponseCode(201));
        HttpRequest.RequestBuilder<Void> builder = HttpRequest.builder(Void.class)
                .endpoint("http://" + server.getHostName() + ":" + server.getPort())
                .path("/container/object")
                .method(HttpMethod.PUT)
                .entity(Payloads.create(content))
                .contentType("application/octet-stream");
        if (contentLength != null) {
            builder.header("Content-Length", contentLength);
        }
        try (Response response = HttpCommand.create(builder.build()).execute()) {
            assertEquals(response.code(), 201);
        }
        return server.takeRequest();
    }

    /** A stream of the given number of bytes that holds none of them. */
    private static final class GeneratedInputStream extends InputStream {
        private long remaining;

        GeneratedInputStream(long length) {
            this.remaining = length;
        }

        @Override
        public int read() {
            if (remaining == 0) return -1;
            remaining--;
            return 'x';
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (remaining == 0) return -1;
            int n = (int) Math.min(len, remaining);
            remaining -= n;
            return n;
        }
    }
}
