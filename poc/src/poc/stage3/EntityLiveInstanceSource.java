package poc.stage3;

import io.mikaple.mixti.shadow.ContainerLiveInstanceSource;

/** Simulates an Entity source backed by a chunked map->array container. */
public final class EntityLiveInstanceSource extends ContainerLiveInstanceSource {
    public EntityLiveInstanceSource(ChunkedContainer container) {
        super("Entity", container.map());
    }
}
