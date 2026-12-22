package com.forkworld.core.model;

import java.util.List;

public record VerifyReport(
        long checkedBlobs,
        long validBlobs,
        long corruptBlobs,
        long missingBlobs,
        long totalRawBytesChecked,
        long durationMillis,
        List<String> errors
) {
    public boolean ok() {
        return corruptBlobs == 0 && missingBlobs == 0;
    }
}
