package poc.stage3;

import io.mikaple.mixti.shadow.ContainerLiveInstanceSource;

/** Simulates a BlockEntity source backed by a weak-reference container. */
public final class BlockEntityLiveInstanceSource extends ContainerLiveInstanceSource {
    private final WeakReferenceContainer container;

    public BlockEntityLiveInstanceSource(WeakReferenceContainer container) {
        super("BlockEntity", container);
        this.container = container;
    }

    @Override
    public java.util.List<Object> snapshot(Class<?> targetClass) {
        container.expunge();
        return super.snapshot(targetClass);
    }
}
