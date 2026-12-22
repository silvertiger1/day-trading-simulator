package com.silvertiger.tradesim.replay;

/** Counts messages the adapter could not translate faithfully. Non-zero values mean the input isn't L3-consistent. */
public final class AdapterStats {
    long translated;
    long duplicateAdds;
    long unknownOrderIds;
    long priceMismatches;
    long oversizedReductions;
    long unknownSides;
    long systemMessages;

    public long translated() { return translated; }
    public long duplicateAdds() { return duplicateAdds; }
    public long unknownOrderIds() { return unknownOrderIds; }
    public long priceMismatches() { return priceMismatches; }
    public long oversizedReductions() { return oversizedReductions; }
    public long unknownSides() { return unknownSides; }
    public long systemMessages() { return systemMessages; }

    public long anomalies() {
        return duplicateAdds + unknownOrderIds + priceMismatches + oversizedReductions + unknownSides;
    }

    @Override
    public String toString() {
        return "AdapterStats{translated=" + translated + ", duplicateAdds=" + duplicateAdds
                + ", unknownOrderIds=" + unknownOrderIds + ", priceMismatches=" + priceMismatches
                + ", oversizedReductions=" + oversizedReductions + ", unknownSides=" + unknownSides
                + ", systemMessages=" + systemMessages + "}";
    }
}
