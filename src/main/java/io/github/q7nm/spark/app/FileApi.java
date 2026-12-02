package io.github.q7nm.spark.app;

import io.github.q7nm.spark.files.image.ImageCompression;
import io.github.q7nm.spark.files.model.FileOffer;
import io.github.q7nm.spark.files.model.FileWorkProgress;
import io.github.q7nm.spark.files.model.FileStorageUsage;
import io.github.q7nm.spark.files.model.FileStorageCleanup;
import io.github.q7nm.spark.files.storage.FileStoragePolicy;
import io.github.q7nm.spark.messaging.model.FileAttachment;
import io.github.q7nm.spark.storage.StorageReport;
import io.github.q7nm.spark.storage.StorageOptimization;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

public interface FileApi {
    enum Kind { OFFER, IMAGE, FORWARD, RETRY, EXPORT, ACCEPT, REJECT, PAUSE, RESUME, CANCEL, REMOVE, POLICY, CLEAN, OPTIMIZE, QUERY }

    record Snapshot(String operationId,Kind kind,String target,FileWorkProgress.Phase phase,
            long processedBytes,long totalBytes) {
        public Snapshot {
            if(processedBytes<0 || totalBytes< -1 || totalBytes>=0 && processedBytes>totalBytes)
                throw new IllegalArgumentException("Invalid local file progress");
        }
        public boolean determinate() { return totalBytes>=0; }
    }

    record Operation<T>(String operationId,CompletionStage<T> completion) {}

    record OfferSummary(String transferId, String fileName, long size,
            FileOffer.State state, boolean outgoing, boolean paused) {}

    List<Snapshot> operations();

    List<OfferSummary> listOffers(int limit, int offset) throws Exception;

    Optional<FileAttachment> attachment(String transferId) throws Exception;

    CompletionStage<Optional<FileAttachment>> attachmentAsync(String transferId);

    CompletionStage<byte[]> previewImage(String peer, String transferId);

    CompletionStage<byte[]> viewerImage(String peer,String transferId);

    CompletionStage<byte[]> thumbnailImage(String peer,String transferId);

    CompletionStage<FileStoragePolicy> policyAsync();

    CompletionStage<FileStorageUsage> usageAsync();

    Operation<String> offer(String peerId,Path source,String caption,String replyToMessageId);

    Operation<String> offerImage(String peerId,Path source,ImageCompression.Mode mode,String caption,String replyToMessageId);

    Operation<String> offerClipboardImage(String peerId,byte[] png,ImageCompression.Mode mode,String caption,String replyToMessageId);

    Operation<String> forward(String peer,String transferId,String destination);

    Operation<String> retry(String peer,String transferId);

    Operation<Void> export(String transferId,Path destination);

    Operation<Boolean> decide(String transferId,boolean accepted);

    Operation<Boolean> pause(String transferId);

    Operation<Boolean> resume(String transferId);

    Operation<Boolean> cancel(String transferId);

    Operation<Boolean> remove(String transferId);

    CompletionStage<StorageReport> storageReport();

    Operation<FileStorageCleanup> cleanStorage(long completedBefore,boolean includeUnexported,boolean confirmed);

    Operation<StorageOptimization> optimizeStorage(boolean confirmed);

    Operation<FileStoragePolicy> setLocalStorage(long quotaBytes,long retentionMillis);

    Operation<Void> setPolicy(FileStoragePolicy policy);
}
