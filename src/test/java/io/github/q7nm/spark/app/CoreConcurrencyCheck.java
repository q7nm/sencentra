package io.github.q7nm.spark.app;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CoreConcurrencyCheck {
    private static void check(boolean value,String message) {
        if(!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        try(var tasks=new BoundedTasks("spark-test-queue",1,2)) {
            var entered=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            var running=tasks.submit(()->{
                entered.countDown();
                release.await();
                return 1;
            });
            check(entered.await(2,TimeUnit.SECONDS),"Task never started");
            var second=tasks.submit(()->2);
            var third=tasks.submit(()->3);
            var rejected=tasks.submit(()->4);
            check(rejected.isCompletedExceptionally(),"Queue overflow accepted");
            release.countDown();
            check(running.get(2,TimeUnit.SECONDS)==1 && second.get(2,TimeUnit.SECONDS)==2
                    && third.get(2,TimeUnit.SECONDS)==3,"Queue execution");
            var started=new CountDownLatch(1);
            var active=tasks.submit(()->{started.countDown();new CountDownLatch(1).await();return 5;});
            check(started.await(2,TimeUnit.SECONDS),"Closing task not started");
            var queued=tasks.submit(()->6);
            tasks.close();
            check(active.isCompletedExceptionally()&&queued.isCompletedExceptionally(),"Close left unresolved tasks");
            check(tasks.awaitTermination(2000),"Worker did not terminate");
            check(tasks.submit(()->7).isCompletedExceptionally(),"Closed queue accepted work");
        }
        try(var events=new AppEventBus()) {
            var entered=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            var refresh=new CountDownLatch(1);
            var delivered=new AtomicInteger();
            var first=new AtomicBoolean(true);
            events.subscribe(event->{
                if(event instanceof AppEvent.MessageDelivered) {
                    delivered.incrementAndGet();
                    if(first.compareAndSet(true,false)) {
                        entered.countDown();
                        try { release.await(); }
                        catch(InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                }
                if(event instanceof AppEvent.ConversationsChanged) refresh.countDown();
            });
            events.publish(new AppEvent.MessageDelivered("first"));
            check(entered.await(2,TimeUnit.SECONDS),"Listener not started");
            for(int i=0;i<10000;i++) events.publish(new AppEvent.MessageDelivered("overflow-"+i));
            check(events.droppedDetails()==10000-AppEventBus.DETAIL_LIMIT,"Event overflow accounting");
            release.countDown();
            check(refresh.await(5,TimeUnit.SECONDS),"Refresh lost during event overload");
            check(delivered.get()==1+AppEventBus.DETAIL_LIMIT,"Unexpected number of detailed events");
        }
        System.out.println("SPARK bounded application queues, shutdown cancellation and event overload checks passed");
    }
}
