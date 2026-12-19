package poc.stage3;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Weak-reference container: map of id -> weak entry + ReferenceQueue expunge; iterator yields WeakReference entries. */
public final class WeakReferenceContainer implements Iterable<Object> {
    private static final class Entry extends WeakReference<Object> {
        final long key;
        Entry(Object referent, ReferenceQueue<Object> queue, long key) {
            super(referent, queue);
            this.key = key;
        }
    }

    private final ConcurrentHashMap<Long, Entry> refs = new ConcurrentHashMap<>();
    private final ReferenceQueue<Object> queue = new ReferenceQueue<>();
    private final AtomicLong nextKey = new AtomicLong(1);
    private final AtomicLong expunged = new AtomicLong();

    public long add(Object obj) {
        long key = nextKey.getAndIncrement();
        refs.put(key, new Entry(obj, queue, key));
        return key;
    }

    public boolean remove(long key) {
        return refs.remove(key) != null;
    }

    public int expunge() {
        int removed = 0;
        Object r;
        while ((r = queue.poll()) != null) {
            if (r instanceof Entry entry) {
                if (refs.remove(entry.key, entry)) {
                    removed++;
                    expunged.incrementAndGet();
                }
            }
        }
        return removed;
    }

    public long expungedCount() {
        return expunged.get();
    }

    public int size() {
        return refs.size();
    }

    @Override
    public Iterator<Object> iterator() {
        expunge();
        List<Object> snapshot = new ArrayList<>(refs.values());
        return snapshot.iterator();
    }
}
