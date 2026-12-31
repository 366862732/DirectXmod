package com.xgdt.dx11.perf.immediate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.xgdt.dx11.perf.PerfConfig;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GuiUploadCoalescerTest {
    private final RecordingEncoder delegate = new RecordingEncoder();
    private final CommandEncoder encoder = this.delegate.encoder();

    @BeforeEach
    void enableOptimization() {
        PerfConfig config = new PerfConfig();
        config.immediateEnabled = true;
        config.guiOptimization = true;
        ImmediateFlags.apply(true, config);
    }

    @AfterEach
    void resetState() {
        GuiUploadCoalescer.resetIfActive();
        ImmediateFlags.apply(false, new PerfConfig());
    }

    @Test
    void adjacentUploadsCoalesceIntoOneWrite() {
        FakeGpuBuffer buffer = new FakeGpuBuffer(64);
        GuiUploadCoalescer.begin();

        stage(buffer, 8, new byte[] {1, 2, 3, 4});
        stage(buffer, 12, new byte[] {5, 6, 7});
        assertTrue(this.delegate.calls.isEmpty());

        GuiUploadCoalescer.flush();

        assertEquals(1, this.delegate.calls.size());
        WriteCall call = this.delegate.calls.get(0);
        assertEquals(8, call.offset());
        assertEquals(7, call.length());
        assertArrayEquals(
            new byte[] {1, 2, 3, 4, 5, 6, 7}, buffer.bytes(8, 7));
    }

    @Test
    void gapSplitsWrites() {
        FakeGpuBuffer buffer = new FakeGpuBuffer(64);
        GuiUploadCoalescer.begin();

        stage(buffer, 8, new byte[] {1, 2, 3, 4});
        stage(buffer, 20, new byte[] {5, 6, 7});
        GuiUploadCoalescer.flush();

        assertEquals(2, this.delegate.calls.size());
        WriteCall first = this.delegate.calls.get(0);
        WriteCall second = this.delegate.calls.get(1);
        assertEquals(8, first.offset());
        assertEquals(4, first.length());
        assertEquals(20, second.offset());
        assertEquals(3, second.length());
        assertArrayEquals(new byte[] {1, 2, 3, 4}, buffer.bytes(8, 4));
        assertArrayEquals(new byte[] {5, 6, 7}, buffer.bytes(20, 3));
    }

    @Test
    void overlappingUploadsPreserveOrder() {
        FakeGpuBuffer buffer = new FakeGpuBuffer(64);
        GuiUploadCoalescer.begin();

        stage(buffer, 8, new byte[] {1, 2, 3, 4});
        stage(buffer, 10, new byte[] {5, 6, 7, 8});
        GuiUploadCoalescer.flush();

        assertEquals(1, this.delegate.calls.size());
        WriteCall call = this.delegate.calls.get(0);
        assertEquals(8, call.offset());
        assertEquals(6, call.length());
        assertArrayEquals(
            new byte[] {1, 2, 5, 6, 7, 8}, buffer.bytes(8, 6));
    }

    @Test
    void interleavedBuffersPackEachRunFromStaging() {
        FakeGpuBuffer first = new FakeGpuBuffer(64);
        FakeGpuBuffer second = new FakeGpuBuffer(64);
        GuiUploadCoalescer.begin();

        stage(first, 8, new byte[] {1, 2, 3});
        stage(second, 16, new byte[] {9, 9});
        stage(first, 11, new byte[] {4, 5});
        GuiUploadCoalescer.flush();

        assertEquals(2, this.delegate.calls.size());
        WriteCall firstCall = this.delegate.calls.get(0);
        WriteCall secondCall = this.delegate.calls.get(1);
        assertEquals(8, firstCall.offset());
        assertEquals(5, firstCall.length());
        assertEquals(16, secondCall.offset());
        assertEquals(2, secondCall.length());
        assertArrayEquals(new byte[] {1, 2, 3, 4, 5}, first.bytes(8, 5));
        assertArrayEquals(new byte[] {9, 9}, second.bytes(16, 2));
    }

    @Test
    void disabledFlagLeavesMappingToCaller() {
        PerfConfig config = new PerfConfig();
        config.immediateEnabled = true;
        config.guiOptimization = false;
        ImmediateFlags.apply(true, config);
        GuiUploadCoalescer.begin();

        FakeGpuBuffer buffer = new FakeGpuBuffer(64);
        assertNull(GuiUploadCoalescer.intercept(
            this.encoder, buffer.slice(0, 4), false, true));
        GuiUploadCoalescer.flush();
        assertTrue(this.delegate.calls.isEmpty());
    }

    private void stage(FakeGpuBuffer buffer, long offset, byte[] bytes) {
        GpuBuffer.MappedView view = GuiUploadCoalescer.intercept(
            this.encoder, buffer.slice(offset, bytes.length), false, true);
        assertNotNull(view);
        view.data().put(bytes);
        view.close();
    }

    private record WriteCall(long offset, long length) {
    }

    private static final class FakeGpuBuffer extends GpuBuffer {
        private final ByteBuffer data;

        FakeGpuBuffer(int size) {
            super(USAGE_VERTEX | USAGE_MAP_WRITE, size);
            this.data = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
        }

        @Override
        public boolean isClosed() {
            return false;
        }

        @Override
        public void close() {
        }

        byte[] bytes(int offset, int length) {
            byte[] result = new byte[length];
            ByteBuffer copy = this.data.duplicate();
            copy.position(offset);
            copy.get(result);
            return result;
        }
    }

    private static final class RecordingEncoder {
        private final List<WriteCall> calls = new ArrayList<>();

        CommandEncoder encoder() {
            return (CommandEncoder) Proxy.newProxyInstance(
                CommandEncoder.class.getClassLoader(),
                new Class<?>[] {CommandEncoder.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("writeToBuffer")
                        && args != null
                        && args.length == 2
                        && args[0] instanceof GpuBufferSlice slice
                        && args[1] instanceof ByteBuffer data) {
                        int length = data.remaining();
                        assertEquals((int) slice.length(), length);
                        FakeGpuBuffer target = (FakeGpuBuffer) slice.buffer();
                        ByteBuffer copy = data.duplicate();
                        ByteBuffer dst = target.data.duplicate();
                        dst.position((int) slice.offset());
                        dst.put(copy);
                        this.calls.add(new WriteCall(slice.offset(), slice.length()));
                        return null;
                    }
                    if (method.getName().equals("toString")) {
                        return "RecordingEncoder";
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    throw new UnsupportedOperationException(method.toString());
                });
        }
    }
}
