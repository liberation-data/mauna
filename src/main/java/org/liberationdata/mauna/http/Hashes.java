package org.liberationdata.mauna.http;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** SHA-256, for the auth check (keys compared by hash, so a key's length doesn't leak) and the response metadata. */
public final class Hashes {

    private Hashes() {}

    /** The SHA-256 digest of these bytes. */
    public static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("every JDK has SHA-256", e);
        }
    }
}
