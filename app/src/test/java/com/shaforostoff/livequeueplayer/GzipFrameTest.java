package com.shaforostoff.livequeueplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;

/** A gzip frame from the peer must not inflate past the frame limit (an OOM kills the process). */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class GzipFrameTest {

  private static byte[] gzip(byte[] raw) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(buf)) {
      gz.write(raw);
    }
    return buf.toByteArray();
  }

  @Test
  public void normalFrameInflates() throws IOException {
    assertEquals(1000, BluetoothQueueBridge.decompress(gzip(new byte[1000])).length);
  }

  @Test
  public void bombIsRejected() throws IOException {
    byte[] bomb = gzip(new byte[9 * 1024 * 1024]); // ~9 KB on the wire
    try {
      BluetoothQueueBridge.decompress(bomb);
      fail("a frame inflating past 8 MB must be rejected");
    } catch (IOException expected) {
    }
  }
}
