package io.github.q7nm.sencentra.peer;

public record DirectoryEntry(String nodeId, String displayName, String nickname,
        boolean contact, boolean discovered, boolean directlyConnected,
        String manualHost, Integer manualPort) {

    public String label() {
        if (nickname != null && !nickname.isBlank())
            return nickname;
        if (displayName != null && !displayName.isBlank())
            return displayName;
        return nodeId;
    }
}
