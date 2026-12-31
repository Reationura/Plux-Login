package com.plux.login;

import java.util.UUID;

public class PlayerData {
    private final UUID uuid;
    private final String username;
    private final String passwordHash;
    private final String email;
    private final String qq;
    private final String totpSecret;
    private final long lastLogin;
    private final long registerTime;
    private final long credentialVersion;
    private final long revision;
    private final long totpLastStep;

    public PlayerData(UUID uuid, String username, String passwordHash, String email, String qq,
                      String totpSecret, long lastLogin, long registerTime) {
        this(uuid, username, passwordHash, email, qq, totpSecret, lastLogin, registerTime,
                0L, 0L, -1L);
    }

    public PlayerData(UUID uuid, String username, String passwordHash, String email, String qq,
                      String totpSecret, long lastLogin, long registerTime,
                      long credentialVersion, long revision, long totpLastStep) {
        this.uuid = uuid;
        this.username = username;
        this.passwordHash = passwordHash;
        this.email = email;
        this.qq = qq;
        this.totpSecret = totpSecret;
        this.lastLogin = lastLogin;
        this.registerTime = registerTime;
        this.credentialVersion = credentialVersion;
        this.revision = revision;
        this.totpLastStep = totpLastStep;
    }

    public UUID getUuid() { return this.uuid; }
    public String getUsername() { return this.username; }
    public String getPasswordHash() { return this.passwordHash; }
    public String getEmail() { return this.email; }
    public String getQq() { return this.qq; }
    public String getTotpSecret() { return this.totpSecret; }

    public boolean is2FAEnabled() {
        return this.totpSecret != null && !this.totpSecret.isEmpty();
    }

    public long getLastLogin() { return this.lastLogin; }
    public long getRegisterTime() { return this.registerTime; }
    public long getCredentialVersion() { return this.credentialVersion; }
    public long getRevision() { return this.revision; }
    public long getTotpLastStep() { return this.totpLastStep; }
}
