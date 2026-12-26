package com.cleanroommc.worldflow.pipeline.isolation;

import net.minecraft.entity.Entity;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Spliterator;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * Drop-in replacement for {@code World.loadedEntityList}: mutations are server-owned
 * (no monitor) and publish a fresh immutable array snapshot; readers (including
 * feature workers) read the volatile snapshot lock-free.
 */
public class WorldFlowEntityList extends ArrayList<Entity> {

    private static final Entity[] EMPTY = new Entity[0];
    private transient volatile Entity[] snapshot = EMPTY;
    private transient int batchDepth;
    private transient boolean batchDirty;

    public WorldFlowEntityList() {
        super();
    }

    public WorldFlowEntityList(int initialCapacity) {
        super(initialCapacity);
    }

    /** Coalesces multiple server-thread mutations into a single volatile array snapshot. */
    public void beginBatch() {
        this.batchDepth++;
    }

    public void endBatch() {
        if (this.batchDepth > 0) {
            this.batchDepth--;
            if (this.batchDepth == 0 && this.batchDirty) {
                this.batchDirty = false;
                this.snapshot = super.toArray(EMPTY);
            }
        }
    }

    private void publishSnapshot() {
        if (this.batchDepth > 0) {
            this.batchDirty = true;
            return;
        }
        this.snapshot = super.toArray(EMPTY);
    }

    @Override
    public boolean add(Entity entity) {
        boolean r = super.add(entity);
        if (r) publishSnapshot();
        return r;
    }

    @Override
    public void add(int index, Entity element) {
        super.add(index, element);
        publishSnapshot();
    }

    @Override
    public boolean addAll(Collection<? extends Entity> c) {
        boolean r = super.addAll(c);
        if (r) publishSnapshot();
        return r;
    }

    @Override
    public boolean addAll(int index, Collection<? extends Entity> c) {
        boolean r = super.addAll(index, c);
        if (r) publishSnapshot();
        return r;
    }

    @Override
    public boolean remove(Object o) {
        boolean r = super.remove(o);
        if (r) publishSnapshot();
        return r;
    }

    @Override
    public Entity remove(int index) {
        Entity e = super.remove(index);
        publishSnapshot();
        return e;
    }

    @Override
    public boolean removeAll(Collection<?> c) {
        boolean r = super.removeAll(c);
        if (r) publishSnapshot();
        return r;
    }

    @Override
    public boolean retainAll(Collection<?> c) {
        boolean r = super.retainAll(c);
        if (r) publishSnapshot();
        return r;
    }

    @Override
    public boolean removeIf(Predicate<? super Entity> filter) {
        boolean r = super.removeIf(filter);
        if (r) publishSnapshot();
        return r;
    }

    @Override
    public void replaceAll(UnaryOperator<Entity> operator) {
        super.replaceAll(operator);
        publishSnapshot();
    }

    @Override
    public void clear() {
        super.clear();
        this.batchDirty = false;
        this.snapshot = EMPTY;
    }

    @Override
    public Entity set(int index, Entity element) {
        Entity old = super.set(index, element);
        publishSnapshot();
        return old;
    }

    @Override
    public void sort(Comparator<? super Entity> c) {
        super.sort(c);
        publishSnapshot();
    }

    @Override
    public int size() {
        return this.snapshot.length;
    }

    @Override
    public boolean isEmpty() {
        return this.snapshot.length == 0;
    }

    @Override
    public Entity get(int index) {
        return this.snapshot[index];
    }

    @Override
    public boolean contains(Object o) {
        Entity[] snap = this.snapshot;
        if (o == null) {
            for (Entity e : snap) if (e == null) return true;
            return false;
        }
        for (Entity e : snap) if (o.equals(e)) return true;
        return false;
    }

    @Override
    public int indexOf(Object o) {
        Entity[] snap = this.snapshot;
        for (int i = 0; i < snap.length; i++) {
            Entity e = snap[i];
            if (o == null ? e == null : o.equals(e)) return i;
        }
        return -1;
    }

    @Override
    public int lastIndexOf(Object o) {
        Entity[] snap = this.snapshot;
        for (int i = snap.length - 1; i >= 0; i--) {
            Entity e = snap[i];
            if (o == null ? e == null : o.equals(e)) return i;
        }
        return -1;
    }

    @Override
    public Object[] toArray() {
        return Arrays.copyOf(this.snapshot, this.snapshot.length, Object[].class);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T[] toArray(T[] a) {
        Entity[] snap = this.snapshot;
        if (a.length < snap.length) {
            return (T[]) Arrays.copyOf(snap, snap.length, a.getClass());
        }
        System.arraycopy(snap, 0, a, 0, snap.length);
        if (a.length > snap.length) a[snap.length] = null;
        return a;
    }

    private static final class SnapshotIterator implements Iterator<Entity> {
        private final Entity[] data;
        private int index;

        SnapshotIterator(Entity[] data) {
            this.data = data;
        }

        @Override
        public boolean hasNext() {
            return this.index < this.data.length;
        }

        @Override
        public Entity next() {
            if (this.index >= this.data.length) {
                throw new java.util.NoSuchElementException();
            }
            return this.data[this.index++];
        }
    }

    @Override
    public Iterator<Entity> iterator() {
        return new SnapshotIterator(this.snapshot);
    }

    @Override
    public ListIterator<Entity> listIterator() {
        return Arrays.asList(this.snapshot).listIterator();
    }

    @Override
    public ListIterator<Entity> listIterator(int index) {
        return Arrays.asList(this.snapshot).listIterator(index);
    }

    @Override
    public void forEach(Consumer<? super Entity> action) {
        for (Entity e : this.snapshot) {
            action.accept(e);
        }
    }

    @Override
    public Spliterator<Entity> spliterator() {
        return Arrays.spliterator(this.snapshot);
    }

    @Override
    public Stream<Entity> stream() {
        return Arrays.stream(this.snapshot);
    }

    @Override
    public Stream<Entity> parallelStream() {
        return Arrays.stream(this.snapshot).parallel();
    }

    @Override
    public List<Entity> subList(int fromIndex, int toIndex) {
        return Arrays.asList(this.snapshot).subList(fromIndex, toIndex);
    }

    @Override
    public boolean containsAll(Collection<?> c) {
        for (Object o : c) if (!this.contains(o)) return false;
        return true;
    }

    @Override
    public void ensureCapacity(int minCapacity) {
        // no-op: snapshot-backed reads, backing ArrayList grows on demand
    }

    @Override
    public void trimToSize() {
        // no-op
    }

    /** Snapshot copy without any lock. */
    public ArrayList<Entity> worldflow$snapshot() {
        Entity[] snap = this.snapshot;
        ArrayList<Entity> copy = new ArrayList<>(snap.length);
        for (Entity e : snap) copy.add(e);
        return copy;
    }
}
