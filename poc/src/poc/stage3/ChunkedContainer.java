package poc.stage3;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Chunked container: map of chunk id -> Object[] slots; source scanner traverses map->array->objects. */
public final class ChunkedContainer {
    private final ConcurrentHashMap<Long, Object[]> chunks = new ConcurrentHashMap<>();
    private final int chunkSize;
    private long nextChunkId = 0;

    public ChunkedContainer(int chunkSize) {
        if (chunkSize <= 0) throw new IllegalArgumentException("chunkSize must be > 0");
        this.chunkSize = chunkSize;
    }

    public synchronized void add(Object obj) {
        if (obj == null) return;
        for (Object[] chunk : chunks.values()) {
            for (int i = 0; i < chunk.length; i++) {
                if (chunk[i] == null) {
                    chunk[i] = obj;
                    return;
                }
            }
        }
        Object[] chunk = new Object[chunkSize];
        chunk[0] = obj;
        chunks.put(nextChunkId++, chunk);
    }

    public synchronized boolean removeByIdentity(Object obj) {
        for (Object[] chunk : chunks.values()) {
            for (int i = 0; i < chunk.length; i++) {
                if (chunk[i] == obj) {
                    chunk[i] = null;
                    return true;
                }
            }
        }
        return false;
    }

    public Map<Long, Object[]> map() {
        return chunks;
    }

    public synchronized int size() {
        int total = 0;
        for (Object[] chunk : chunks.values()) {
            for (Object o : chunk) if (o != null) total++;
        }
        return total;
    }
}
