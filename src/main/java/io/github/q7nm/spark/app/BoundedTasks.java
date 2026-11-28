package io.github.q7nm.spark.app;

import java.util.*;
import java.util.concurrent.*;

final class BoundedTasks implements AutoCloseable {
    private final ThreadPoolExecutor executor;
    private final Set<CompletableFuture<?>> pending=new HashSet<>();
    private boolean closed;

    BoundedTasks(String name,int workers,int capacity) {
        executor=new ThreadPoolExecutor(workers,workers,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(capacity),task->{
            Thread thread=new Thread(task,name);
            thread.setDaemon(true);
            return thread;
        });
    }

    synchronized <T> CompletableFuture<T> submit(Callable<T> action) {
        Objects.requireNonNull(action);
        var result=new CompletableFuture<T>();
        if(closed) {
            result.completeExceptionally(new RejectedExecutionException("Task queue closed"));
            return result;
        }
        pending.add(result);
        try {
            executor.execute(()->{
                T value=null;
                Throwable failure=null;
                try {
                    if(result.isDone() || Thread.currentThread().isInterrupted()) throw new CancellationException();
                    value=action.call();
                } catch(Throwable e) {
                    failure=e;
                }
                synchronized(this) {
                    if(!pending.remove(result)) return;
                }
                if(failure==null) result.complete(value);
                else result.completeExceptionally(failure);
            });
        } catch(RejectedExecutionException e) {
            pending.remove(result);
            result.completeExceptionally(e);
        }
        return result;
    }

    @Override public void close() {
        List<CompletableFuture<?>> abandoned;
        synchronized(this) {
            if(closed) return;
            closed=true;
            executor.shutdownNow();
            abandoned=List.copyOf(pending);
            pending.clear();
        }
        abandoned.forEach(future->future.completeExceptionally(new CancellationException("Task queue closed")));
    }

    boolean awaitTermination(long millis) throws InterruptedException {
        return executor.awaitTermination(millis,TimeUnit.MILLISECONDS);
    }
}
