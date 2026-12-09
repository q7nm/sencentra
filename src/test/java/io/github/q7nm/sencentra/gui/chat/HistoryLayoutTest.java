package io.github.q7nm.sencentra.gui.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("unit")
@Tag("history-search")
final class HistoryLayoutTest {

    private static final List<String> ORIGINAL = List.of("spacer", "message:a", "message:b", "message:c", "message:d",
            "operations");

    @ParameterizedTest(name = "retirement mask {0}")
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 })
    void retiringRowsKeepOrderWhileMessagesArrive(int mask) {
        var next = new ArrayList<String>();
        var retiring = new HashSet<String>();
        next.add("spacer");
        for (int i = 0; i < 4; i++) {
            String id = Character.toString('a' + i);
            if ((mask & (1 << i)) == 0)
                next.add("message:" + id);
            else
                retiring.add(id);
        }
        next.add("operations");
        assertEquals(ORIGINAL, ChatHistory.retainRetiringRows(next, ORIGINAL, retiring));
        assertEquals(next, ChatHistory.retainRetiringRows(next, ORIGINAL, Set.of()));
        var appended = new ArrayList<>(next);
        appended.add(appended.size() - 1, "message:e");
        var displayed = ChatHistory.retainRetiringRows(appended, ORIGINAL, retiring);
        assertEquals(ORIGINAL, displayed.stream().filter(ORIGINAL::contains).toList());
        assertEquals(appended,
                displayed.stream().filter(
                        key -> !key.startsWith("message:") || !retiring.contains(key.substring("message:".length())))
                        .toList());
    }

    @Test
    void returningRowsAreNotDuplicatedAndOnlyActiveRetirementsAreRetained() {
        assertEquals(ORIGINAL, ChatHistory.retainRetiringRows(ORIGINAL, ORIGINAL, Set.of("b")));
        assertEquals(List.of("spacer", "message:b", "message:d", "operations"),
                ChatHistory.retainRetiringRows(List.of("spacer", "message:d", "operations"), ORIGINAL, Set.of("b")));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({ "initial bottom alignment,530,530,110,110", "middle deletion grows spacer,530,340,110,300",
            "repeated alignment is stable,530,530,300,300", "new message shrinks spacer,530,600,300,230",
            "long history uses minimum spacer,530,900,110,12", "viewport shrink,430,530,300,200",
            "viewport growth,630,530,300,400", "remaining operations included,530,580,300,250",
            "empty content leaves room for base padding,530,12,12,530" })
    void bottomPaddingTracksHistoryHeight(String scenario, int viewport, int measured, int old, int expected) {
        assertEquals(expected, ChatHistory.paddingForHistory(viewport, measured, old), scenario);
    }
}
