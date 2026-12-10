package io.github.q7nm.sencentra.app;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@Tag("component")
@Tag("core-hardening")
@Timeout(10)
@ExtendWith(MockitoExtension.class)
final class AppEventBusTest {

    @Mock
    private Consumer<AppEvent> failing;

    @Mock
    private Consumer<AppEvent> removed;

    @Test
    void aFailingListenerDoesNotBlockOtherListenersOrLaterPublications() throws InterruptedException {
        var first = new AppEvent.NetworkChanged();
        var second = new AppEvent.ConversationsChanged();
        var firstDelivered = new CountDownLatch(1);
        var secondDelivered = new CountDownLatch(1);
        doThrow(new IllegalStateException("Injected callback failure")).when(failing).accept(first);
        try (var bus = new AppEventBus()) {
            bus.subscribe(failing);
            bus.subscribe(removed).run();
            bus.subscribe(event -> {
                if (event.equals(first))
                    firstDelivered.countDown();
                if (event.equals(second))
                    secondDelivered.countDown();
            });
            bus.publish(first);
            assertTrue(firstDelivered.await(3, TimeUnit.SECONDS));
            bus.publish(second);
            assertTrue(secondDelivered.await(3, TimeUnit.SECONDS));
            verify(failing).accept(first);
            verify(failing).accept(second);
            verifyNoInteractions(removed);
        }
    }
}
