package io.mikaple.mixti.shadow;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Cleaner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Slack-slot int handle mode. The shadow class declares an {@code int $id}
 * field in existing object padding (at least 4 bytes of slack). The id indexes
 * a lock-free slots array; a {@link Cleaner} frees the slot when the target
 * object becomes unreachable. Reads/writes of the fast path use VarHandle
 * acquire/release and an {@link AtomicReferenceArray} without locks; only a
 * rare slots-array growth is synchronized.
 */
public final class IdMode implements StorageMode {
    private static final SlotTable SLOTS = new SlotTable();
    private static final Cleaner CLEANER = Cleaner.create();

    private final Class<?> shadowClass;
    private final VarHandle idHandle;
    private final long idOffset;

    public IdMode(Class<?> shadowClass, long idOffset) {
        if (shadowClass == null) {
            throw new IllegalArgumentException("shadowClass is required");
        }
        this.shadowClass = shadowClass;
        this.idOffset = idOffset;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(shadowClass, MethodHandles.lookup());
            this.idHandle = lookup.findVarHandle(shadowClass, "$id", int.class);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("Unable to resolve int $id VarHandle on " + shadowClass.getName(), e);
        }
    }

    public long idOffset() {
        return idOffset;
    }

    public Class<?> shadowClass() {
        return shadowClass;
    }

    /** Diagnostic for tests: number of currently installed slots. */
    public static int liveSlotCount() {
        return SLOTS.liveSlots();
    }

    @Override
    public String name() {
        return "id";
    }

    @Override
    public Object get(Object target, String mixin, String field) {
        if (target == null) {
            throw new NullPointerException("Cannot read mixin field " + mixin + "." + field + " on null target");
        }
        int id = (int) idHandle.getAcquire(target);
        if (id == 0) {
            return null;
        }
        Slot slot = SLOTS.get(id);
        return slot == null ? null : slot.map.get(storageKey(mixin, field));
    }

    @Override
    public void set(Object target, String mixin, String field, Object value) {
        if (target == null) {
            throw new NullPointerException("Cannot write mixin field " + mixin + "." + field + " on null target");
        }
        String key = storageKey(mixin, field);
        if (value == null) {
            int id = (int) idHandle.getAcquire(target);
            if (id == 0) {
                return;
            }
            Slot slot = SLOTS.get(id);
            if (slot != null) {
                slot.map.remove(key);
            }
            return;
        }
        int id = ensureId(target);
        Slot slot = SLOTS.get(id);
        if (slot == null) {
            throw new IllegalStateException("$id " + id + " has no live slot (stale/non-zero padding before swap?)");
        }
        slot.map.put(key, value);
    }

    private int ensureId(Object target) {
        int id = (int) idHandle.getAcquire(target);
        if (id != 0) {
            return id;
        }
        for (;;) {
            int candidate = SLOTS.prepare();
            if (idHandle.compareAndSet(target, 0, candidate)) {
                // Hold `target` strongly in this frame until the cleaner is registered.
                final int assigned = candidate;
                CLEANER.register(target, () -> SLOTS.release(assigned));
                return assigned;
            }
            SLOTS.release(candidate);
            id = (int) idHandle.getAcquire(target);
            if (id != 0) {
                return id;
            }
        }
    }

    private static String storageKey(String mixin, String field) {
        return StorageKeys.of(mixin, field);
    }

    private static final class Slot {
        final ConcurrentHashMap<String, Object> map = new ConcurrentHashMap<>();
    }

    private static final class SlotTable {
        private static final int INITIAL_CAPACITY = 1024;
        private final AtomicInteger nextId = new AtomicInteger(1);
        private final ConcurrentLinkedQueue<Integer> freeIds = new ConcurrentLinkedQueue<>();
        private final Object growLock = new Object();
        private volatile AtomicReferenceArray<Slot> slots = new AtomicReferenceArray<>(INITIAL_CAPACITY);

        int prepare() {
            Integer freed = freeIds.poll();
            int id = freed != null ? freed : nextId.getAndIncrement();
            ensureCapacity(id);
            slots.set(id, new Slot());
            return id;
        }

        private void ensureCapacity(int id) {
            if (id < slots.length()) {
                return;
            }
            synchronized (growLock) {
                AtomicReferenceArray<Slot> current = slots;
                if (id < current.length()) {
                    return;
                }
                int capacity = current.length();
                while (capacity <= id) {
                    if (capacity > (1 << 29)) {
                        throw new IllegalStateException("IdMode slots array capacity exhausted");
                    }
                    capacity <<= 1;
                }
                AtomicReferenceArray<Slot> grown = new AtomicReferenceArray<>(capacity);
                for (int i = 1; i < current.length(); i++) {
                    grown.set(i, current.get(i));
                }
                slots = grown;
            }
        }

        Slot get(int id) {
            AtomicReferenceArray<Slot> current = slots;
            return id > 0 && id < current.length() ? current.get(id) : null;
        }

        void release(int id) {
            AtomicReferenceArray<Slot> current = slots;
            if (id > 0 && id < current.length()) {
                current.set(id, null);
            }
            freeIds.offer(id);
        }

        int liveSlots() {
            AtomicReferenceArray<Slot> current = slots;
            int count = 0;
            for (int i = 1; i < current.length(); i++) {
                if (current.get(i) != null) {
                    count++;
                }
            }
            return count;
        }
    }
}
