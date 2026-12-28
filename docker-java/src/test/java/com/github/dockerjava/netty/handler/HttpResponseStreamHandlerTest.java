package com.github.dockerjava.netty.handler;

import com.github.dockerjava.core.async.ResultCallbackTemplate;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.ReferenceCountUtil;
import org.apache.commons.io.IOUtils;
import org.junit.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;

import static com.github.dockerjava.netty.handler.HttpResponseStreamHandler.HttpResponseInputStream;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * @author Alexander Koshevoy
 */
public class HttpResponseStreamHandlerTest {
    @Test
    public void testNoBytesSkipped() throws Exception {
        ResultCallbackTest callback = new ResultCallbackTest();
        HttpResponseStreamHandler streamHandler = new HttpResponseStreamHandler(callback);
        ChannelHandlerContext ctx = Mockito.mock(ChannelHandlerContext.class);
        ByteBuf buffer = generateByteBuf();
        ByteBuf readBuffer = buffer.copy();
        assertEquals(1, buffer.refCnt());
        streamHandler.channelRead(ctx, buffer);
        streamHandler.channelInactive(ctx);
        assertEquals(0, buffer.refCnt());
        try (InputStream inputStream = callback.getInputStream()) {
            assertTrue(IOUtils.contentEquals(inputStream, new ByteBufInputStream(readBuffer)));
        }
        ReferenceCountUtil.release(readBuffer);
    }

    @Test
    public void testReadByteByByte() throws Exception {
        ResultCallbackTest callback = new ResultCallbackTest();
        HttpResponseStreamHandler streamHandler = new HttpResponseStreamHandler(callback);
        ChannelHandlerContext ctx = Mockito.mock(ChannelHandlerContext.class);
        ByteBuf buffer = generateByteBuf();
        ByteBuf readBuffer = buffer.copy();
        assertEquals(1, buffer.refCnt());
        streamHandler.channelRead(ctx, buffer);
        streamHandler.channelInactive(ctx);
        assertEquals(0, buffer.refCnt());
        try (InputStream inputStream = callback.getInputStream()) {
            for (int i = 0; i < readBuffer.readableBytes(); i++) {
                int b = inputStream.read();
                assertEquals(readBuffer.getUnsignedByte(i), b);
            }
            assertTrue(inputStream.read() == -1);
        }
        ReferenceCountUtil.release(readBuffer);
    }

    @Test
    public void testCloseResponseStreamBeforeWrite() throws Exception {
        HttpResponseInputStream inputStream = new HttpResponseInputStream();
        ByteBuf buffer = generateByteBuf();

        ByteBuf late = generateByteBuf();

        inputStream.write(buffer);
        inputStream.close();
        inputStream.write(late);

        assertEquals(0, buffer.refCnt());
        assertEquals(0, late.refCnt());
    }

    @Test
    public void testReadIntoOffset() throws Exception {
        byte[] target = new byte[400];

        try (HttpResponseInputStream inputStream = new HttpResponseInputStream()) {
            inputStream.write(generateByteBuf());
            assertEquals(100, inputStream.read(target, 0, 100));
            assertEquals(156, inputStream.read(target, 100, 300));
        }

        for (int i = 0; i < 256; i++) {
            assertEquals((byte) i, target[i]);
        }
    }

    @Test(expected = IndexOutOfBoundsException.class)
    public void testReadNothingBehindTheArray() throws Exception {
        new HttpResponseInputStream().read(new byte[1], 2, 0);
    }

    @Test(timeout = 30_000)
    public void testCloseResponseStreamOnWrite() throws Exception {
        final HttpResponseInputStream inputStream = new HttpResponseInputStream();

        final ByteBuf buffer = generateByteBuf();
        final ByteBuf blocked = generateByteBuf();

        final CountDownLatch firstWrite = new CountDownLatch(1);

        Thread writer = new Thread(() -> {
            try {
                inputStream.write(buffer);
                firstWrite.countDown();
                inputStream.write(blocked);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        });
        writer.setDaemon(true);
        writer.start();

        firstWrite.await();
        assertTrue(inputStream.read() != -1);

        // the second write has to wait until the first buffer is read completely
        while (writer.getState() != Thread.State.WAITING) {
            assertTrue(writer.isAlive());
            Thread.sleep(10L);
        }
        inputStream.close();

        writer.join();
        assertEquals(0, buffer.refCnt());
        assertEquals(0, blocked.refCnt());
    }

    @Test
    public void testInterruptedWriteReleasesBuffer() throws Exception {
        try (HttpResponseInputStream inputStream = new HttpResponseInputStream()) {
            ByteBuf blocked = generateByteBuf();
            inputStream.write(generateByteBuf());

            // the second write has to wait until the first buffer is read
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> inputStream.write(blocked));
            assertEquals(0, blocked.refCnt());
        }
    }

    @Test(expected = IOException.class)
    public void testReadClosedResponseStream() throws Exception {
        HttpResponseInputStream inputStream = new HttpResponseInputStream();
        ByteBuf buffer = generateByteBuf();

        inputStream.write(buffer);
        inputStream.close();
        inputStream.read();
    }

    private ByteBuf generateByteBuf() {
        byte[] array = new byte[256];
        for (int i = 0; i < array.length; i++) {
            array[i] = (byte) i;
        }
        return Unpooled.copiedBuffer(array);
    }

    private static class ResultCallbackTest extends ResultCallbackTemplate<ResultCallbackTest, InputStream> {
        private InputStream stream;

        @Override
        public void onNext(InputStream stream) {
            this.stream = stream;
        }

        private InputStream getInputStream() {
            return stream;
        }
    }
}
