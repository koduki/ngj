package yame.runtime;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM structured concurrency helper over virtual threads ({@link Thread#ofVirtual()}).
 */
public final class ScopeRuntime {
    private ScopeRuntime() {}

    public static Scope openScope() {
        return new Scope();
    }

    public static TaskHandle forkDetached(Callable<Object> body) {
        Objects.requireNonNull(body, "body");
        TaskHandle handle = new TaskHandle(body, null);
        handle.start();
        return handle;
    }

    public static final class Scope implements AutoCloseable {
        private final List<TaskHandle> tasks = new ArrayList<>();
        private final Object lock = new Object();

        public TaskHandle fork(Callable<Object> body) {
            Objects.requireNonNull(body, "body");
            TaskHandle handle = new TaskHandle(body, this);
            synchronized (lock) {
                tasks.add(handle);
            }
            handle.start();
            return handle;
        }

        void cancelSiblings(TaskHandle failed) {
            List<TaskHandle> snapshot;
            synchronized (lock) {
                snapshot = new ArrayList<>(tasks);
            }
            for (TaskHandle task : snapshot) {
                if (task != failed) {
                    task.cancel();
                }
            }
        }

        /**
         * Join all forked child tasks on normal scope exit.
         * Unobserved task failures are reported as Err(ScopeError); otherwise returns Ok(bodyValue),
         * or preserves an existing ScopeError Result if bodyAlreadyScopeResult is true.
         */
        public AbstractMap.SimpleImmutableEntry<Object, Object> complete(Object bodyValue, boolean bodyAlreadyScopeResult) {
            List<TaskHandle> snapshot;
            synchronized (lock) {
                snapshot = new ArrayList<>(tasks);
            }
            Throwable firstUnobserved = null;
            for (TaskHandle task : snapshot) {
                task.awaitCompletion();
                if (!task.isObserved() && task.getFailure() != null && firstUnobserved == null) {
                    firstUnobserved = task.getFailure();
                }
            }
            if (firstUnobserved != null) {
                String msg = firstUnobserved.getMessage() != null
                    ? firstUnobserved.getMessage()
                    : firstUnobserved.getClass().getSimpleName();
                return new AbstractMap.SimpleImmutableEntry<>("Err", "ScopeError:" + msg);
            }
            if (bodyAlreadyScopeResult && bodyValue instanceof Map.Entry<?, ?> existing) {
                return new AbstractMap.SimpleImmutableEntry<>(existing.getKey(), existing.getValue());
            }
            return new AbstractMap.SimpleImmutableEntry<>("Ok", bodyValue);
        }

        /**
         * Cancel unfinished child tasks and wait for all forked tasks to terminate before scope exit.
         */
        public void cancelAndClose() {
            List<TaskHandle> snapshot;
            synchronized (lock) {
                snapshot = new ArrayList<>(tasks);
            }
            for (TaskHandle task : snapshot) {
                task.cancel();
            }
            for (TaskHandle task : snapshot) {
                task.awaitCompletion();
            }
        }

        @Override
        public void close() {
            cancelAndClose();
        }
    }

    public static final class TaskHandle {
        private final Callable<Object> body;
        private final Scope owner;
        private final AtomicReference<Object> result = new AtomicReference<>();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final AtomicBoolean observed = new AtomicBoolean(false);
        private volatile Thread thread;

        TaskHandle(Callable<Object> body, Scope owner) {
            this.body = body;
            this.owner = owner;
        }

        void start() {
            Thread vt = Thread.ofVirtual().unstarted(() -> {
                try {
                    result.set(body.call());
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                    if (owner != null) {
                        owner.cancelSiblings(this);
                    }
                }
            });
            this.thread = vt;
            vt.start();
        }

        void cancel() {
            Thread vt = this.thread;
            if (vt != null) {
                vt.interrupt();
            }
        }

        void awaitCompletion() {
            Thread vt = this.thread;
            if (vt != null) {
                joinUninterruptibly(vt);
            }
        }

        boolean isObserved() {
            return observed.get();
        }

        Throwable getFailure() {
            return failure.get();
        }

        public AbstractMap.SimpleImmutableEntry<Object, Object> join() {
            observed.set(true);
            awaitCompletion();
            Throwable err = failure.get();
            if (err != null) {
                String msg = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
                return new AbstractMap.SimpleImmutableEntry<>("Err", "TaskError:" + msg);
            }
            return new AbstractMap.SimpleImmutableEntry<>("Ok", result.get());
        }
    }

    public static <T> T runScoped(Callable<T> task) {
        Objects.requireNonNull(task, "task");
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread vt = Thread.ofVirtual().start(() -> {
            try {
                result.set(task.call());
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        joinUninterruptibly(vt);
        if (failure.get() != null) {
            throw propagate(failure.get());
        }
        return result.get();
    }

    public static <A, B> Pair<A, B> forkJoin(Callable<A> first, Callable<B> second) {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");

        AtomicReference<A> resA = new AtomicReference<>();
        AtomicReference<B> resB = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread t1 = Thread.ofVirtual().unstarted(() -> {
            try {
                resA.set(first.call());
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });
        Thread t2 = Thread.ofVirtual().unstarted(() -> {
            try {
                resB.set(second.call());
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });

        t1.start();
        t2.start();
        joinAll(List.of(t1, t2), failure);

        if (failure.get() != null) {
            throw propagate(failure.get());
        }
        return new Pair<>(resA.get(), resB.get());
    }

    public static <T> List<T> forkAll(List<Callable<T>> tasks) {
        Objects.requireNonNull(tasks, "tasks");
        if (tasks.isEmpty()) {
            return List.of();
        }
        int n = tasks.size();
        List<AtomicReference<T>> slots = new ArrayList<>(n);
        List<Thread> threads = new ArrayList<>(n);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int i = 0; i < n; i++) {
            Callable<T> task = Objects.requireNonNull(tasks.get(i), "task[" + i + "]");
            AtomicReference<T> slot = new AtomicReference<>();
            slots.add(slot);
            threads.add(Thread.ofVirtual().unstarted(() -> {
                try {
                    slot.set(task.call());
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }));
        }

        for (Thread t : threads) {
            t.start();
        }
        joinAll(threads, failure);

        if (failure.get() != null) {
            throw propagate(failure.get());
        }
        List<T> results = new ArrayList<>(n);
        for (AtomicReference<T> slot : slots) {
            results.add(slot.get());
        }
        return List.copyOf(results);
    }

    private static void joinAll(List<Thread> threads, AtomicReference<Throwable> failure) {
        boolean interrupted = false;
        for (Thread t : threads) {
            while (true) {
                try {
                    t.join();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                    for (Thread other : threads) {
                        other.interrupt();
                    }
                    failure.compareAndSet(null, e);
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinUninterruptibly(Thread t) {
        boolean interrupted = false;
        while (true) {
            try {
                t.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
                t.interrupt();
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static RuntimeException propagate(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new IllegalStateException("Scoped virtual task failed", t);
    }
}
