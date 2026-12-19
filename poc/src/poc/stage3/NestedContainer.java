package poc.stage3;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Nested container: map of group -> CopyOnWriteArrayList; source scanner traverses map->list->objects. */
public final class NestedContainer {
    private final ConcurrentHashMap<String, List<Object>> groups = new ConcurrentHashMap<>();

    public void add(String group, Object obj) {
        groups.computeIfAbsent(group, k -> new CopyOnWriteArrayList<>()).add(obj);
    }

    public boolean remove(String group, Object obj) {
        List<Object> list = groups.get(group);
        return list != null && list.removeIf(o -> o == obj);
    }

    public boolean removeByIdentity(Object obj) {
        boolean removed = false;
        for (List<Object> list : groups.values()) {
            if (list.removeIf(o -> o == obj)) removed = true;
        }
        return removed;
    }

    public Map<String, List<Object>> map() {
        return groups;
    }

    public int size() {
        int total = 0;
        for (List<Object> list : groups.values()) total += list.size();
        return total;
    }
}
