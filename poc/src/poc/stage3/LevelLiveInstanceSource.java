package poc.stage3;

import io.mikaple.mixti.shadow.ContainerLiveInstanceSource;

/** Simulates a Level source backed by a nested map->list container. */
public final class LevelLiveInstanceSource extends ContainerLiveInstanceSource {
    public LevelLiveInstanceSource(NestedContainer container) {
        super("Level", container.map());
    }
}
