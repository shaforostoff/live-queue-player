package com.shaforostoff.livequeueplayer;

import com.shaforostoff.livequeueplayer.FileBrowserQueueActivity.QueueEntry;

import java.util.ArrayList;
import java.util.List;

/**
 * The Play Queue's rows, and the bookkeeping every edit must keep right: which row is playing, the
 * Service's saved playback offset that moves with it, and the insert anchor. No views and no I/O,
 * so it is tested on the JVM; the activity repaints, persists and syncs the Service around it.
 */
final class PlayQueue {

    final List<QueueEntry> entries = new ArrayList<>();
    /** Row of the playing track, or -1. */
    int playing = -1;
    /** The playback offset saved in {@link QueueStore}; shifts with the playing row. */
    int offset = 0;
    /** Entry id that new tracks are inserted above; 0 for none. */
    int anchorEntryId = 0;

    /** Row of the entry with {@code id}, or -1. */
    int indexOf(int id) {
        if (id <= 0) return -1;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).id == id) return i;
        }
        return -1;
    }

    /** Row of the insert anchor, or -1 when none is set or its track is gone. */
    int anchorIndex() {
        return indexOf(anchorEntryId);
    }

    /** Where added tracks go: above the anchor, else at the end. */
    int insertionPoint() {
        int a = anchorIndex();
        return a >= 0 ? a : entries.size();
    }

    /** Inserts {@code added} at row {@code at}; at or above the playing row pushes it down. */
    void insert(int at, List<QueueEntry> added) {
        entries.addAll(at, added);
        if (playing >= 0 && at <= playing) {
            playing += added.size();
            offset += added.size();
        }
    }

    /**
     * Removes row {@code position}, unless it is out of range or the loaded track ({@code
     * trackLoaded}: the Service holds a player for {@link #playing}). Removing the anchor clears it.
     * False when nothing was removed.
     */
    boolean remove(int position, boolean trackLoaded) {
        if (position < 0 || position >= entries.size()) return false;
        if (position == playing && trackLoaded) return false;
        if (anchorEntryId > 0 && entries.get(position).id == anchorEntryId) anchorEntryId = 0;
        entries.remove(position);
        if (position == playing) {
            playing = -1;
        } else if (position < playing) {
            playing--;
            if (trackLoaded && offset > 0) offset--;
        }
        return true;
    }

    /** Moves row {@code from} to {@code to}, carrying the playing row along. False if out of range. */
    boolean move(int from, int to) {
        if (from == to || from < 0 || to < 0 || from >= entries.size() || to >= entries.size()) return false;
        entries.add(to, entries.remove(from));
        if (playing == from) {
            playing = to;
        } else if (from < to && playing > from && playing <= to) {
            playing--;
        } else if (from > to && playing >= to && playing < from) {
            playing++;
        }
        return true;
    }

    /** Makes row {@code position} the anchor, or clears it if it already is. False if out of range. */
    boolean toggleAnchor(int position) {
        if (position < 0 || position >= entries.size()) return false;
        int id = entries.get(position).id;
        anchorEntryId = anchorEntryId == id ? 0 : id;
        return true;
    }

    /**
     * Drops the anchor once playback has reached or passed it: inserting above a track that already
     * played makes no sense. Returns the row that lost it, or -1 when nothing changed.
     */
    int clearAnchorIfPlaybackReached() {
        if (anchorEntryId <= 0 || playing < 0) return -1;
        int ai = anchorIndex();
        if (ai < 0 || playing < ai) return -1;
        anchorEntryId = 0;
        return ai;
    }
}
