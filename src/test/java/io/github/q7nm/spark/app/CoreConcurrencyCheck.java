package io.github.q7nm.spark.app;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CoreConcurrencyCheck {
    private static void check(boolean value,String message) {
        if(!value) throw new AssertionError(message);
    }

    private static void checkRecipientIsolation() throws Exception {
        var root=java.nio.file.Files.createTempDirectory("spark-recipient-outbox-");
        try {
            var database=new io.github.q7nm.spark.storage.DatabaseManager(root.resolve("spark.db"));
            database.initialize();
            var storage=new io.github.q7nm.spark.storage.messaging.MessageStorage(database);
            String source="a".repeat(64), slow="b".repeat(64), fast="c".repeat(64);
            long now=System.currentTimeMillis();
            for (var message : java.util.List.of(
                    new io.github.q7nm.spark.messaging.model.Message("slow-1",source,slow,new byte[0],new byte[]{1},now-4,"QUEUED",false,true),
                    new io.github.q7nm.spark.messaging.model.Message("slow-2",source,slow,new byte[0],new byte[]{1},now-3,"QUEUED",false),
                    new io.github.q7nm.spark.messaging.model.Message("fast-1",source,fast,new byte[0],new byte[]{1},now-2,"QUEUED",false),
                    new io.github.q7nm.spark.messaging.model.Message("fast-2",source,fast,new byte[0],new byte[]{1},now-1,"QUEUED",false))) {
                storage.saveMessage(message);
            }
            check(storage.findNextPending(source,now).orElseThrow().messageId().equals("slow-1"),"Pending order");
            check(storage.findNextPending(source,now,java.util.Set.of(slow)).orElseThrow().messageId().equals("fast-1"),"Recipient exclusion");
            check(storage.findNextPending(source,now,java.util.Set.of(slow,fast)).isEmpty(),"Excluded recipient selected");
            var slowStarted=new CountDownLatch(1);
            var releaseSlow=new CountDownLatch(1);
            var fastStarted=new CountDownLatch(1);
            var releaseFast=new CountDownLatch(1);
            var fastSecond=new CountDownLatch(1);
            var slowSecond=new CountDownLatch(1);
            var failure=new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var seen=new java.util.concurrent.ConcurrentLinkedQueue<String>();
            try (var queue=new RecipientOutbox(2)) {
                RecipientOutbox.Pending pending=excluded->storage.findNextPending(source,System.currentTimeMillis(),excluded);
                java.util.function.Consumer<io.github.q7nm.spark.messaging.model.Message> deliver=message->{
                    try {
                        long tick=System.currentTimeMillis();
                        check(storage.reserveAttempt(message.messageId(),tick,tick+60000),"Duplicate reservation");
                        seen.add(message.messageId());
                        switch(message.messageId()) {
                            case "slow-1" -> {slowStarted.countDown();releaseSlow.await();}
                            case "fast-1" -> {fastStarted.countDown();releaseFast.await();}
                            case "fast-2" -> fastSecond.countDown();
                            case "slow-2" -> slowSecond.countDown();
                            default -> throw new AssertionError("Unexpected delivery");
                        }
                    } catch(Throwable e) {failure.compareAndSet(null,e);}
                };
                try {
                    queue.dispatch(pending,deliver);
                    check(slowStarted.await(5,TimeUnit.SECONDS),"Slow recipient never started");
                    check(fastStarted.await(5,TimeUnit.SECONDS),"Fast recipient blocked by slow recipient");
                    queue.dispatch(pending,deliver);
                    check(seen.size()==2,"Concurrent attempts for a single recipient");
                    releaseFast.countDown();
                    long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                    while(fastSecond.getCount()!=0 && System.nanoTime()<deadline) {
                        queue.dispatch(pending,deliver);
                        fastSecond.await(20,TimeUnit.MILLISECONDS);
                    }
                    check(fastSecond.getCount()==0,"Second fast message blocked by slow recipient");
                    check(slowSecond.getCount()==1,"Second slow message ran before first completed");
                    releaseSlow.countDown();
                    deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                    while(slowSecond.getCount()!=0 && System.nanoTime()<deadline) {
                        queue.dispatch(pending,deliver);
                        slowSecond.await(20,TimeUnit.MILLISECONDS);
                    }
                    check(slowSecond.getCount()==0,"Slow recipient did not resume");
                    check(failure.get()==null,"Delivery worker failure: "+failure.get());
                } finally {
                    releaseSlow.countDown();
                    releaseFast.countDown();
                }
                queue.close();
                check(queue.awaitTermination(5000),"Outbox workers did not terminate");
            }
        } finally {
            try(var files=java.nio.file.Files.walk(root)) {
                for(var file:files.sorted(java.util.Comparator.reverseOrder()).toList())
                    java.nio.file.Files.deleteIfExists(file);
            }
        }
        System.out.println("SPARK independent recipient outbox checks passed");
    }

    private static void checkEndpointRetries() {
        var retries = new EndpointRetryCache();
        var old = new io.github.q7nm.spark.peer.PeerAddress("old", "192.168.1.135", 57726, null);
        var moved = new io.github.q7nm.spark.peer.PeerAddress("old", "192.168.1.135", 57727, null);
        var replacement = new io.github.q7nm.spark.peer.PeerAddress("new", "192.168.1.135", 57726, null);
        long now = 1000;
        check(retries.ready(old,now),"First endpoint attempt denied");
        retries.failed(old,now);
        check(!retries.ready(old,now),"Failed endpoint retried immediately");
        check(retries.ready(moved,now),"New port was blocked");
        check(retries.ready(replacement,now),"Another Node ID at the same endpoint was blocked");
        check(retries.ready(old,now+EndpointRetryCache.FIRST_DELAY),"Endpoint never recovered");
        now += EndpointRetryCache.FIRST_DELAY;
        retries.failed(old,now);
        check(!retries.ready(old,now+EndpointRetryCache.FIRST_DELAY),"Repeated failures did not back off");
        retries.succeeded(old);
        check(retries.ready(old,now),"Successful connection did not reset backoff");
        var v6 = new io.github.q7nm.spark.peer.PeerAddress("old","[FD05::1]",57726,null);
        var same = new io.github.q7nm.spark.peer.PeerAddress("old","fd05::1",57726,null);
        retries.failed(v6,now);
        check(!retries.ready(same,now),"Equivalent host spelling bypassed backoff");
        for (int i=0;i<EndpointRetryCache.CAPACITY;i++) {
            retries.failed(new io.github.q7nm.spark.peer.PeerAddress("peer-"+i,"localhost",57725,null),now);
        }
        check(retries.ready(v6,now),"Failure cache did not evict old entries");
        System.out.println("SPARK dynamic endpoint retry isolation checks passed");
    }

    public static void main(String[] args) throws Exception {
        checkEndpointRetries();
        checkRecipientIsolation();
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
