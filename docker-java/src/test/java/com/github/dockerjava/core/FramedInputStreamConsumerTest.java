package com.github.dockerjava.core;

import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.transport.DockerHttpClient;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;

public class FramedInputStreamConsumerTest {

    /**
     * Large enough to fill the buffer several times.
     */
    private static final byte[] OUTPUT = new byte[10_000];

    static {
        for (int i = 0; i < OUTPUT.length; i++) {
            // Starts with a byte that does not look like a frame.
            OUTPUT[i] = (byte) ('a' + i / 1000);
        }
    }

    @Test
    public void framesCanBeKept() {
        byte[] stream = ByteBuffer.allocate(8 + OUTPUT.length).put((byte) 1).put(new byte[3]).putInt(OUTPUT.length).put(OUTPUT).array();
        assertArrayEquals(OUTPUT, read(stream));
    }

    @Test
    public void framesOfTerminalsCanBeKept() {
        assertArrayEquals(OUTPUT, read(OUTPUT));
    }

    private static byte[] read(byte[] stream) {
        List<Frame> frames = new ArrayList<>();
        new FramedInputStreamConsumer(new ResultCallback.Adapter<Frame>() {
            @Override
            public void onNext(Frame frame) {
                frames.add(frame);
            }
        }).accept(new Response(stream));

        ByteArrayOutputStream result = new ByteArrayOutputStream();
        frames.forEach(frame -> result.write(frame.getPayload(), 0, frame.getPayload().length));
        return result.toByteArray();
    }

    private static final class Response implements DockerHttpClient.Response {
        private final byte[] body;

        private Response(byte[] body) {
            this.body = body;
        }

        @Override
        public int getStatusCode() {
            return 200;
        }

        @Override
        public Map<String, List<String>> getHeaders() {
            return Collections.emptyMap();
        }

        @Override
        public InputStream getBody() {
            return new ByteArrayInputStream(body);
        }

        @Override
        public void close() {
        }
    }
}
