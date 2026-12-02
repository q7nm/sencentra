package io.github.q7nm.spark.app;

import io.github.q7nm.spark.app.FileOperations.OfferSummary;
import io.github.q7nm.spark.app.FileOperations.Operation;
import io.github.q7nm.spark.app.FileOperations.Snapshot;
import io.github.q7nm.spark.files.image.ImageCompression;
import io.github.q7nm.spark.files.storage.FileSpool;
import io.github.q7nm.spark.files.storage.FileStoragePolicy;
import io.github.q7nm.spark.messaging.model.FileAttachment;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

public interface FileApi {
    List<Snapshot> operations();

    List<OfferSummary> listOffers(int limit, int offset) throws Exception;

    Optional<FileAttachment> attachment(String transferId) throws Exception;

    CompletionStage<Optional<FileAttachment>> attachmentAsync(String transferId);

    CompletionStage<byte[]> previewImage(String peer, String transferId);

    CompletionStage<byte[]> viewerImage(String peer,String transferId);

    CompletionStage<byte[]> thumbnailImage(String peer,String transferId);

    CompletionStage<FileStoragePolicy> policyAsync();

    CompletionStage<FileSpool.Usage> usageAsync();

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

    CompletionStage<io.github.q7nm.spark.storage.StorageMaintenance.Report> storageReport();

    Operation<FileSpool.Cleanup> cleanStorage(long completedBefore,boolean includeUnexported,boolean confirmed);

    Operation<io.github.q7nm.spark.storage.StorageMaintenance.Optimization> optimizeStorage(boolean confirmed);

    Operation<FileStoragePolicy> setLocalStorage(long quotaBytes,long retentionMillis);

    Operation<Void> setPolicy(FileStoragePolicy policy);
}
