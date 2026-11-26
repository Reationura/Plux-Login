package com.plux.login.importer.authme;

import java.util.regex.Pattern;

/** Algorithms understood by PluxLogin's PasswordService. Other hashes remain importable but need reset. */
public final class AuthMeHashClassifier {
    private static final Pattern BCRYPT =
            Pattern.compile("^\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}$");
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-fA-F]{64}$");

    private AuthMeHashClassifier() {}

    public static String classify(String hash) {
        if (hash == null || hash.isEmpty()) return "UNKNOWN";
        if (BCRYPT.matcher(hash).matches()) return "BCRYPT";
        if (SHA256.matcher(hash).matches()) return "SHA256";
        if (hash.startsWith("$SHA$")) return "AUTHME_SHA";
        if (hash.startsWith("pbkdf2_sha256$")) return "PBKDF2_SHA256";
        return "UNKNOWN";
    }

    public static boolean isSupported(String hash) {
        return !"UNKNOWN".equals(classify(hash));
    }
}
