package com.shaforostoff.livequeueplayer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.shaforostoff.livequeueplayer.FileBrowserQueueActivity.QueueEntry;

import org.junit.Test;

import java.util.Collections;

/** The queue's row bookkeeping: the playing row, the saved offset and the anchor follow every edit. */
public class PlayQueueTest {

  /** Rows a..d (ids 1..4) with b playing, the Service's offset on b. */
  private static PlayQueue abcd() {
    PlayQueue q = new PlayQueue();
    for (String n : new String[]{"a", "b", "c", "d"}) q.entries.add(new QueueEntry(n, null, n.charAt(0) - 'a' + 1));
    q.playing = 1;
    q.offset = 1;
    return q;
  }

  private static String names(PlayQueue q) {
    StringBuilder sb = new StringBuilder();
    for (QueueEntry e : q.entries) sb.append(e.name);
    return sb.toString();
  }

  private static QueueEntry entry(String name) {
    return new QueueEntry(name, null);
  }

  @Test
  public void insertAbovePlayingShiftsRowAndOffset() {
    PlayQueue q = abcd();
    q.insert(0, Collections.singletonList(entry("x")));
    assertEquals("xabcd", names(q));
    assertEquals(2, q.playing);
    assertEquals(2, q.offset);
  }

  @Test
  public void insertBelowPlayingLeavesThemAlone() {
    PlayQueue q = abcd();
    q.insert(q.insertionPoint(), Collections.singletonList(entry("x")));
    assertEquals("abcdx", names(q));
    assertEquals(1, q.playing);
    assertEquals(1, q.offset);
  }

  @Test
  public void anchorIsWhereTracksGoAndRemovingItClearsIt() {
    PlayQueue q = abcd();
    assertTrue(q.toggleAnchor(3)); // d
    q.insert(q.insertionPoint(), Collections.singletonList(entry("x")));
    assertEquals("abcxd", names(q));
    assertTrue(q.remove(4, true));
    assertEquals(0, q.anchorEntryId);
  }

  @Test
  public void removingAboveTheLoadedTrackShiftsRowAndOffset() {
    PlayQueue q = abcd();
    assertTrue(q.remove(0, true));
    assertEquals("bcd", names(q));
    assertEquals(0, q.playing);
    assertEquals(0, q.offset);
  }

  @Test
  public void theLoadedTrackCannotBeRemoved_anUnloadedOneCan() {
    PlayQueue q = abcd();
    assertFalse(q.remove(1, true));
    assertEquals("abcd", names(q));
    assertTrue(q.remove(1, false));
    assertEquals(-1, q.playing);
  }

  @Test
  public void moveCarriesThePlayingRow() {
    PlayQueue q = abcd();
    q.move(1, 3);
    assertEquals("acdb", names(q));
    assertEquals(3, q.playing);
    q.move(3, 0);
    assertEquals(0, q.playing);
    q.move(2, 1); // rows below the playing one
    assertEquals(0, q.playing);
    assertFalse(q.move(0, 9));
  }

  @Test
  public void anchorGoesOncePlaybackReachesIt() {
    PlayQueue q = abcd();
    q.toggleAnchor(2); // c, still ahead
    assertEquals(-1, q.clearAnchorIfPlaybackReached());
    q.playing = 2;
    assertEquals(2, q.clearAnchorIfPlaybackReached());
    assertEquals(0, q.anchorEntryId);
  }
}
