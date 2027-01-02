package org.jenkinsci.plugins.scripted_cloud;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.TaskListener;
import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Passes everything that is written on to a listener, and keeps the last part of it.
 *
 * <p>The log of an agent is the natural place for the output of its commands, but that log does not last. Jenkins
 * empties it when an inbound agent connects, and deletes it together with the node. The part that is kept here is
 * written back to the agent log after the agent has connected, and goes to the system log when a command fails.
 */
final class Transcript extends OutputStream {

    /** How many bytes are kept. This is enough for the end of the output of any reasonable script. */
    private static final int LIMIT = 64 * 1024;

    private final OutputStream delegate;

    private final ByteArrayOutputStream kept = new ByteArrayOutputStream();

    private boolean truncated;

    Transcript(@NonNull TaskListener listener) {
        this.delegate = listener.getLogger();
    }

    /**
     * A listener that writes through this transcript. Closing it does not close the listener that the transcript
     * passes its output on to.
     */
    @NonNull
    StreamTaskListener listener() {
        return new StreamTaskListener(this, StandardCharsets.UTF_8);
    }

    @Override
    public synchronized void write(int b) throws IOException {
        delegate.write(b);
        kept.write(b);
        trim();
    }

    @Override
    public synchronized void write(@NonNull byte[] b, int off, int len) throws IOException {
        delegate.write(b, off, len);
        kept.write(b, off, len);
        trim();
    }

    private void trim() {
        if (kept.size() > 2 * LIMIT) {
            byte[] all = kept.toByteArray();
            kept.reset();
            kept.write(all, all.length - LIMIT, LIMIT);
            truncated = true;
        }
    }

    @Override
    public void flush() throws IOException {
        delegate.flush();
    }

    /** Leaves the underlying listener open, because it outlives the transcript. */
    @Override
    public void close() throws IOException {
        delegate.flush();
    }

    synchronized byte[] toByteArray() {
        return kept.toByteArray();
    }

    @Override
    public synchronized String toString() {
        return (truncated ? "[...]\n" : "")
                + kept.toString(StandardCharsets.UTF_8).stripTrailing();
    }
}
