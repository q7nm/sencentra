package io.github.q7nm.spark.app;

import io.github.q7nm.spark.files.image.ImageCompression;
import io.github.q7nm.spark.files.model.FileWorkProgress;
import io.github.q7nm.spark.files.model.FileOffer;
import io.github.q7nm.spark.files.storage.FileStoragePolicy;
import io.github.q7nm.spark.files.storage.FileSpool;
import io.github.q7nm.spark.files.transfer.FileTransferService;
import io.github.q7nm.spark.files.transfer.LiveFileTransferService;
import io.github.q7nm.spark.messaging.model.FileAttachment;
import io.github.q7nm.spark.protocol.payload.files.FileControl;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

public final class FileOperations implements FileApi, AutoCloseable {
    public enum Kind { OFFER, IMAGE, FORWARD, RETRY, EXPORT, ACCEPT, REJECT, PAUSE, RESUME, CANCEL, REMOVE, POLICY, CLEAN, OPTIMIZE, QUERY }

    public record Snapshot(String operationId,Kind kind,String target,FileWorkProgress.Phase phase,
            long processedBytes,long totalBytes) {
        public Snapshot {
            if(processedBytes<0 || totalBytes< -1 || totalBytes>=0 && processedBytes>totalBytes)
                throw new IllegalArgumentException("Invalid local file progress");
        }
        public boolean determinate() { return totalBytes>=0; }
    }

    public record Operation<T>(String operationId,CompletionStage<T> completion) {}

    public record OfferSummary(String transferId, String fileName, long size,
            FileOffer.State state, boolean outgoing, boolean paused) {}

    private io.github.q7nm.spark.storage.StorageMaintenance maintenance;

    void setMaintenance(io.github.q7nm.spark.storage.StorageMaintenance value) {
        maintenance=Objects.requireNonNull(value);
    }

    private final FileTransferService transfers;
    private final LiveFileTransferService live;
    private final FileOperationQueue queue;
    private final FileOperationQueue reader=new FileOperationQueue(()->{},"spark-local-file-query");

    FileOperations(FileTransferService transfers,LiveFileTransferService live,Runnable changed) {
        this.transfers=Objects.requireNonNull(transfers);
        this.live=Objects.requireNonNull(live);
        this.queue=new FileOperationQueue(changed);
    }

    @Override
    public List<Snapshot> operations() { return queue.snapshots(); }

    @Override
    public List<OfferSummary> listOffers(int limit, int offset) throws Exception {
        return transfers.list(limit, offset).stream()
                .map(offer -> new OfferSummary(offer.manifest().transferId(), offer.manifest().fileName(),
                        offer.manifest().size(), offer.state(), offer.outgoing(), offer.paused()))
                .toList();
    }

    @Override
    public Optional<FileAttachment> attachment(String transferId) throws Exception {
        return transfers.attachment(transferId);
    }

    @Override
    public CompletionStage<Optional<FileAttachment>> attachmentAsync(String transferId) {
        return reader.submit(Kind.QUERY,transferId,work->transfers.attachment(transferId)).completion();
    }

    @Override
    public CompletionStage<byte[]> previewImage(String peer, String transferId) {
        return reader.submit(Kind.QUERY, transferId, work -> transfers.previewImage(peer, transferId)).completion();
    }

    @Override
    public CompletionStage<byte[]> viewerImage(String peer,String transferId){
        return reader.submit(Kind.QUERY,transferId,work->transfers.previewImage(peer,transferId,
                ImageCompression.MAX_EDGE)).completion();
    }

    @Override
    public CompletionStage<byte[]> thumbnailImage(String peer,String transferId){
        return reader.submit(Kind.QUERY,transferId,work->transfers.previewImage(peer,transferId,244)).completion();
    }

    @Override
    public CompletionStage<FileStoragePolicy> policyAsync() {
        return reader.submit(Kind.QUERY,"local",work->transfers.policy()).completion();
    }

    @Override
    public CompletionStage<FileSpool.Usage> usageAsync() {
        return reader.submit(Kind.QUERY,"local",work->transfers.usage()).completion();
    }

    @Override
    public Operation<String> offer(String peerId,Path source,String caption,String replyToMessageId) {
        Objects.requireNonNull(source);
        return queue.submit(Kind.OFFER,peerId,work ->
                transfers.offer(peerId,source,caption,replyToMessageId,work).transferId());
    }

    @Override
    public Operation<String> offerImage(String peerId,Path source,ImageCompression.Mode mode,String caption,String replyToMessageId) {
        Objects.requireNonNull(source);
        Objects.requireNonNull(mode);
        return queue.submit(Kind.IMAGE,peerId,work ->
                transfers.offerImage(peerId,source,mode,caption,replyToMessageId,work).transferId());
    }

    @Override
    public Operation<String> offerClipboardImage(String peerId,byte[] png,ImageCompression.Mode mode,String caption,String replyToMessageId){
        Objects.requireNonNull(png);Objects.requireNonNull(mode);
        if(png.length==0||png.length>ImageCompression.MAX_INPUT_BYTES)throw new IllegalArgumentException("Clipboard image too large");
        byte[] owned=png.clone();
        try{
            Operation<String> operation=queue.submit(Kind.IMAGE,peerId,work->
                    transfers.offerClipboardImage(peerId,owned,mode,caption,replyToMessageId,work).transferId());
            operation.completion().whenComplete((value,error)->java.util.Arrays.fill(owned,(byte)0));
            return operation;
        }catch(RuntimeException error){java.util.Arrays.fill(owned,(byte)0);throw error;}
    }

    @Override
    public Operation<String> forward(String peer,String transferId,String destination) {
        return queue.submit(Kind.FORWARD,transferId,work->transfers.copyAttachment(peer,transferId,destination,false,work).transferId());
    }

    @Override
    public Operation<String> retry(String peer,String transferId) {
        return queue.submit(Kind.RETRY,transferId,work->transfers.copyAttachment(peer,transferId,peer,true,work).transferId());
    }

    @Override
    public Operation<Void> export(String transferId,Path destination) {
        Objects.requireNonNull(destination);
        return queue.submit(Kind.EXPORT,transferId,work -> {
            live.export(transferId,destination,work);
            return null;
        });
    }

    @Override
    public Operation<Boolean> decide(String transferId,boolean accepted) {
        return queue.submit(accepted?Kind.ACCEPT:Kind.REJECT,transferId,work -> transfers.decide(transferId,accepted));
    }

    @Override
    public Operation<Boolean> pause(String transferId) { return lifecycle(transferId,FileControl.Type.PAUSE,Kind.PAUSE); }
    @Override
    public Operation<Boolean> resume(String transferId) { return lifecycle(transferId,FileControl.Type.RESUME,Kind.RESUME); }
    @Override
    public Operation<Boolean> cancel(String transferId) { return lifecycle(transferId,FileControl.Type.CANCEL,Kind.CANCEL); }

    private Operation<Boolean> lifecycle(String transferId,FileControl.Type type,Kind kind) {
        return queue.submit(kind,transferId,work -> transfers.lifecycle(transferId,type));
    }

    @Override
    public Operation<Boolean> remove(String transferId) {
        return queue.submit(Kind.REMOVE,transferId,work -> transfers.removeLocalCopy(transferId));
    }

    @Override
    public CompletionStage<io.github.q7nm.spark.storage.StorageMaintenance.Report> storageReport() {
        return reader.submit(Kind.QUERY,"storage",work->maintenance.report()).completion();
    }

    @Override
    public Operation<FileSpool.Cleanup> cleanStorage(long completedBefore,boolean includeUnexported,boolean confirmed) {
        return queue.submit(Kind.CLEAN,"storage",work->maintenance.clean(completedBefore,includeUnexported,confirmed));
    }

    @Override
    public Operation<io.github.q7nm.spark.storage.StorageMaintenance.Optimization> optimizeStorage(boolean confirmed) {
        return queue.submit(Kind.OPTIMIZE,"storage",work->maintenance.optimize(confirmed));
    }

    @Override
    public Operation<FileStoragePolicy> setLocalStorage(long quotaBytes,long retentionMillis) {
        return queue.submit(Kind.POLICY,"local",work->transfers.configureStorage(quotaBytes,retentionMillis));
    }

    @Override
    public Operation<Void> setPolicy(FileStoragePolicy policy) {
        Objects.requireNonNull(policy);
        return queue.submit(Kind.POLICY,"local",work -> {
            transfers.setPolicy(policy);
            return null;
        });
    }

    @Override public void close() {
        queue.close();
        reader.close();
    }
}
