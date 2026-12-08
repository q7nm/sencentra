package io.github.q7nm.sencentra.files.messaging;

import java.util.Optional;
import io.github.q7nm.sencentra.files.crypto.FileManifest;
import io.github.q7nm.sencentra.files.model.FileAttachmentMetadata;
import io.github.q7nm.sencentra.messaging.model.ConversationMessage;
import io.github.q7nm.sencentra.messaging.model.FileAttachment;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;

public interface FileMessages {

    void queueFileOffer(FileManifest manifest, byte[] key, String caption, String replyToMessageId,
            boolean forwarded, FileAttachmentMetadata.Presentation presentation) throws Exception;

    void queueFileDecision(String peerId, String transferId, boolean accepted) throws Exception;

    void queueFileLifecycle(String peerId, String transferId, FileControl.Type type, long revision)
            throws Exception;

    ConversationMessage messageForCopy(String peer, String id) throws Exception;

    Optional<FileAttachment> findFileAttachment(String transferId) throws Exception;

    FileControl readFileOffer(String transferId) throws Exception;

    FileManifest readFileManifest(String transferId) throws Exception;

    void notifyConversationsChanged();

    @FunctionalInterface
    interface Completion {

        boolean queueFileCompletion(String transferId) throws Exception;
    }

    interface Delivery extends Completion {

        FileControl readFileOffer(String transferId) throws Exception;
    }
}
