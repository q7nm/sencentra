package io.github.q7nm.sencentra.cli;

import static io.github.q7nm.sencentra.i18n.Translations.tr;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import io.github.q7nm.sencentra.app.NodeRuntime;
import io.github.q7nm.sencentra.files.image.ImageCompression;
import io.github.q7nm.sencentra.protocol.payload.files.FileControl;
import io.github.q7nm.sencentra.routing.Route;

final class FileCommands {

    private final NodeRuntime runtime;

    FileCommands(NodeRuntime runtime) {
        this.runtime = runtime;
    }

    void fileProgress(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: file-progress <transferId>");
        var progress = runtime.getFileOperations().attachmentAsync(parts[1]).toCompletableFuture().get()
                .orElseThrow(() -> new IllegalArgumentException("Unknown attachment"));
        System.out.println(
                "File progress: " + progress.confirmedBytes() + "/" + progress.size() + " bytes; " + progress.phase()
                        + "; localPaused=" + progress.localPaused() + tr("; remotePaused=") + progress.remotePaused()
                        + tr("; localCopy=") + progress.localCopyAvailable() + tr("; exported=") + progress.exported());
    }

    void saveFile(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: file-save <transferId> <path>");
        runtime.getFileOperations().export(parts[1], Path.of(parts[2])).completion().toCompletableFuture().get();
        System.out.println(tr("File saved."));
    }

    void removeFile(String[] parts) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: file-remove <transferId>");
        System.out.println(runtime.getFileOperations().remove(parts[1]).completion().toCompletableFuture().get()
                ? tr("Local file copy removed.")
                : tr("No removable file copy."));
    }

    void offerFile(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: file-offer <nodeId> <path>");
        var id = runtime.getFileOperations().offer(parts[1], Path.of(parts[2]), "", null).completion()
                .toCompletableFuture().get();
        System.out.println(tr("File offer queued: ") + id);
    }

    void offerImage(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: image-offer <nodeId> <original|compressed> <path>");
        String[] target = parts[2].split("\\s+", 2);
        if (target.length != 2)
            throw new IllegalArgumentException("Usage: image-offer <nodeId> <original|compressed> <path>");
        var mode = switch (target[0]) {
            case "original" -> ImageCompression.Mode.ORIGINAL;
            case "compressed" -> ImageCompression.Mode.COMPRESSED;
            default -> throw new IllegalArgumentException("Unknown image mode");
        };
        var id = runtime.getFileOperations().offerImage(parts[1], Path.of(target[1]), mode, "", null).completion()
                .toCompletableFuture().get();
        System.out.println(tr("File offer queued: ") + id);
    }

    void offerFileReply(String[] parts) throws Exception {
        if (parts.length != 3)
            throw new IllegalArgumentException("Usage: file-reply <nodeId> <messageId> <path>");
        String[] target = parts[2].split("\\s+", 2);
        if (target.length != 2)
            throw new IllegalArgumentException("Usage: file-reply <nodeId> <messageId> <path>");
        var id = runtime.getFileOperations().offer(parts[1], Path.of(target[1]), "", target[0]).completion()
                .toCompletableFuture().get();
        System.out.println(tr("File offer queued: ") + id);
    }

    void listFileOffers(String[] parts) throws Exception {
        int offset = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
        if (parts.length > 2)
            throw new IllegalArgumentException("Usage: file-offers [offset]");
        for (var offer : runtime.getFileTransfers().list(50, offset)) {
            var file = offer.manifest();
            System.out.println(file.transferId() + " " + (offer.outgoing() ? "OUT" : "IN") + " " + offer.state()
                    + (offer.paused() && offer.state().name().equals("ACCEPTED") ? "/PAUSED" : "") + " " + file.size()
                    + tr(" bytes ") + file.fileName());
        }
    }

    void decideFile(String[] parts, boolean accepted) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: file-accept|file-reject <transferId>");
        boolean changed = runtime.getFileOperations().decide(parts[1], accepted).completion().toCompletableFuture()
                .get();
        System.out.println(changed ? tr("File decision queued.") : tr("File offer already decided."));
    }

    void fileLifecycle(String[] parts, FileControl.Type type) throws Exception {
        if (parts.length != 2)
            throw new IllegalArgumentException("Usage: file-pause|file-resume|file-cancel <transferId>");
        var operation = switch (type) {
            case PAUSE -> runtime.getFileOperations().pause(parts[1]);
            case RESUME -> runtime.getFileOperations().resume(parts[1]);
            case CANCEL -> runtime.getFileOperations().cancel(parts[1]);
            default -> throw new IllegalArgumentException("Invalid lifecycle command");
        };
        System.out.println(operation.completion().toCompletableFuture().get() ? tr("File lifecycle control queued.")
                : tr("File lifecycle unchanged."));
    }

    void findFileRoute(String[] parts) throws Exception {
        if (parts.length != 3) {
            throw new IllegalArgumentException("Usage: file-route <nodeId> <MiB> [excludedNodeId ...]");
        }
        String[] options = parts[2].split("\\s+");
        long mib = Long.parseLong(options[0]);
        if (mib < 1 || mib > 1_048_576) {
            throw new IllegalArgumentException("Invalid file size in MiB");
        }
        var excluded = Arrays.asList(options).subList(1, options.length);
        var routes = runtime.findFileRoutes(parts[1], mib * 1024 * 1024, excluded).get(35, TimeUnit.SECONDS);

        System.out.println(ConsoleColors.bold(tr("Permitted file routes (") + mib + tr(" MiB)")));
        for (int i = 0; i < routes.size(); i++) {
            Route route = routes.get(i);
            System.out.printf(Locale.ROOT, tr("%s hops=%d cost=%.1f %s%n"), i == 0 ? "[PRIMARY]" : "[BACKUP " + i + "]",
                    route.hopCount(), runtime.getRouteScore(route), String.join(" -> ", route.path()));
        }
        System.out.println(tr("Policy checked; no file was transferred."));
    }
}
