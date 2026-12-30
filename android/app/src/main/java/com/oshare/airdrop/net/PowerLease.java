package com.oshare.airdrop.net;

import java.io.File;
import java.io.IOException;

/** One heartbeat per process. A closing sheet must never remove another PID's lease. */
final class PowerLease {
    static final long TTL_MS = 20_000L;
    private final File directory;
    private final File own;

    PowerLease(File files, int pid) {
        directory = new File(files, "power-leases");
        own = new File(directory, Integer.toString(pid));
    }

    void renew() throws IOException {
        if (!directory.isDirectory() && !directory.mkdir() && !directory.isDirectory()) {
            throw new IOException("cannot create " + directory);
        }
        if (!own.createNewFile() && !own.setLastModified(System.currentTimeMillis())) {
            throw new IOException("cannot renew " + own);
        }
    }

    void release() {
        own.delete();
    }

    boolean otherActive() {
        File[] leases = directory.listFiles();
        if (leases == null) {
            return directory.exists();
        }
        for (File lease : leases) {
            if (!lease.equals(own)) {
                long age = System.currentTimeMillis() - lease.lastModified();
                if (age >= 0 && age < TTL_MS) {
                    return true;
                }
            }
        }
        return false;
    }
}
