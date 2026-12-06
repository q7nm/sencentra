package io.github.q7nm.sencentra.gui.chat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class HistoryLayoutCheck {

    public static void main(String[] args) {
        List<String> old = List.of("spacer", "message:a", "message:b", "message:c", "message:d", "operations");
        int cases = 0;
        for (int mask = 0; mask < 16; mask++) {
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
            require(ChatHistory.retainRetiringRows(next, old, retiring).equals(old), "row order during retirement");
            require(ChatHistory.retainRetiringRows(next, old, Set.of()).equals(next), "removal after retirement");
            var appended = new ArrayList<>(next);
            appended.add(appended.size() - 1, "message:e");
            var displayed = ChatHistory.retainRetiringRows(appended, old, retiring);
            require(displayed.stream().filter(old::contains).toList().equals(old), "concurrent arrival keeps order");
            require(displayed.stream().filter(key -> !key.startsWith("message:")
                    || !retiring.contains(key.substring("message:".length()))).toList().equals(appended),
                    "concurrent arrival preserved");
            cases += 4;
        }
        require(ChatHistory.retainRetiringRows(old, old, Set.of("b")).equals(old), "returning row not duplicated");
        require(ChatHistory.retainRetiringRows(List.of("spacer", "message:d", "operations"), old, Set.of("b"))
                .equals(List.of("spacer", "message:b", "message:d", "operations")), "only active retirements retained");
        System.out.println("Sencentra history layout key checks passed: " + (cases + 2));
    }

    private static void require(boolean value, String reason) {
        if (!value)
            throw new AssertionError(reason);
    }
}
