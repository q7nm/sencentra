package io.github.q7nm.sencentra.cli;



final class CommandText {

    private CommandText() {
    }

    static String rootMessage(Throwable error) {
        Throwable current = error;

        while (current.getCause() != null) {
            current = current.getCause();
        }

        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    static String commandTail(String line) {
        String[] parts = line.trim().split("\\s+", 2);
        if (parts.length != 2 || parts[1].isBlank())
            throw new IllegalArgumentException("Missing command argument");
        return parts[1];
    }
}
