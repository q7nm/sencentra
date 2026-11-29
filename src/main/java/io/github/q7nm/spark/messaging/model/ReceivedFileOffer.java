package io.github.q7nm.spark.messaging.model;

public record ReceivedFileOffer(String transferId,String sourceId,String fileName,String caption,boolean photo) {
    public ReceivedFileOffer(String transferId,String sourceId,String fileName,String caption){
        this(transferId,sourceId,fileName,caption,false);
    }
}
