// Copyright 2026 The Cobalt Authors. All Rights Reserved.
// Use of this source code is governed by a BSD-style license found in LICENSE.

package dev.cobalt.app;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

final class HubMembership {
  enum Status {
    ACTIVE, EXPIRED, RECOVERY, BLOCKED, DEVICE_LIMIT, DEVICE_CLASS_LIMIT,
    DEVICE_CLASS_REQUIRED, UPDATE_REQUIRED, UNAVAILABLE
  }

  private static final String PRODUCT = "SUPERTUBE";
  private static final String AGENT_PACKAGE = "net.isinnet.agent";
  private static final int MIN_TICKET_AGENT_BUILD = 11;
  private static final String CLIENT_ID = "supertube-tv";
  private static final String OAUTH_SCOPE = "openid offline_access app:bootstrap";
  private static final String API_BASE = "https://api.isinnet.net";
  private static final String IDENTITY_BASE = "https://id.isinnet.net";
  private static final String KEY_ALIAS = "supertube-hub-session-v2";
  private static final String PREFS = "supertube_hub_identity";
  private static final String INSTALLATION_ID = "installation_id";
  private static final int DEFAULT_RECHECK_SECONDS = 3600;
  private static final int URL_SAFE = android.util.Base64.URL_SAFE
      | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING;

  private static final Object IDENTITY_LOCK = new Object();
  private static final SecureRandom RANDOM = new SecureRandom();

  private static long leaseUntil;
  private static long recheckAt;

  private final Context context;
  private final AtomicFile sessionFile;

  HubMembership(Context context) {
    this.context = context.getApplicationContext();
    sessionFile = new AtomicFile(new File(this.context.getNoBackupFilesDir(), "hub_app_session_v2"));
  }

  static long remainingLeaseMillis() {
    return Math.max(0, leaseUntil - SystemClock.elapsedRealtime());
  }

  static void useLease(Result result) {
    leaseUntil = result.deadline;
    recheckAt = SystemClock.elapsedRealtime() + result.recheckAfterMillis;
  }

  static long remainingUntilRecheckMillis() {
    return Math.max(0, recheckAt - SystemClock.elapsedRealtime());
  }

  static void clearLease() {
    leaseUntil = 0;
    recheckAt = 0;
  }

  DeviceAuthorization beginAuthorization() throws Exception {
    JSONObject response = formRequest(
        IDENTITY_BASE + "/oauth/device/code",
        new String[][] {
          {"client_id", CLIENT_ID},
          {"scope", OAUTH_SCOPE},
        },
        true);
    byte[] random = new byte[32];
    RANDOM.nextBytes(random);
    String verifier = android.util.Base64.encodeToString(random, URL_SAFE);
    byte[] digest = MessageDigest.getInstance("SHA-256")
        .digest(verifier.getBytes(StandardCharsets.US_ASCII));
    String challenge = android.util.Base64.encodeToString(digest, URL_SAFE);
    return new DeviceAuthorization(
        response.getString("device_code"),
        response.getString("user_code"),
        response.getInt("expires_in"),
        response.getInt("interval"), verifier, challenge);
  }

  @SuppressWarnings("deprecation")
  boolean supportsTicketHandoff() {
    try {
      PackageInfo info = context.getPackageManager().getPackageInfo(AGENT_PACKAGE, 0);
      return (Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode)
          >= MIN_TICKET_AGENT_BUILD;
    } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {
      return false;
    }
  }

  static boolean ticketRouteUnavailable(int status, String code) {
    return status == 404 && (code.isEmpty() || "NOT_FOUND".equals(code));
  }

  static Intent agentHome() {
    return new Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        .setClassName(AGENT_PACKAGE, AGENT_PACKAGE + ".MainActivity")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
  }

  static Intent handoffRequest(DeviceAuthorization authorization, boolean legacy) {
    Intent intent = new Intent(legacy ? "net.isinnet.agent.APP_HANDOFF"
        : "net.isinnet.agent.APP_HANDOFF_TICKET")
        .setClassName(AGENT_PACKAGE, AGENT_PACKAGE + ".AppHandoffActivity")
        .putExtra("userCode", authorization.userCode);
    if (!legacy) intent.putExtra("codeChallenge", authorization.challenge);
    return intent;
  }

  Response redeemTicket(DeviceAuthorization authorization, String ticket) throws Exception {
    if (ticket == null || !ticket.matches("[A-Za-z0-9_-]{43}")) {
      throw new GeneralSecurityException("Invalid Agent handoff ticket");
    }
    byte[] body = new JSONObject()
        .put("ticket", ticket)
        .put("clientId", CLIENT_ID)
        .put("deviceCode", authorization.deviceCode)
        .put("codeVerifier", authorization.verifier)
        .toString().getBytes(StandardCharsets.UTF_8);
    HttpURLConnection connection = (HttpURLConnection) URI.create(
        API_BASE + "/v1/agent/app-handoffs/redeem").toURL().openConnection();
    try {
      connection.setRequestMethod("POST");
      connection.setInstanceFollowRedirects(false);
      connection.setConnectTimeout(8000);
      connection.setReadTimeout(8000);
      connection.setUseCaches(false);
      connection.setDoOutput(true);
      connection.setRequestProperty("Accept", "application/json");
      connection.setRequestProperty("Content-Type", "application/json");
      connection.setFixedLengthStreamingMode(body.length);
      try (OutputStream output = connection.getOutputStream()) {
        output.write(body);
      }
      int status = connection.getResponseCode();
      if (status == HttpURLConnection.HTTP_NO_CONTENT) {
        return new Response(status, new JSONObject());
      }
      return new Response(status, readJson(connection, status));
    } finally {
      connection.disconnect();
    }
  }

  static Status deniedStatus(int status, String code) {
    if (status == 426 && "APP_VERSION_TOO_OLD".equals(code)) return Status.UPDATE_REQUIRED;
    switch (code) {
      case "DEVICE_LIMIT_REACHED": return Status.DEVICE_LIMIT;
      case "DEVICE_CLASS_LIMIT_REACHED": return Status.DEVICE_CLASS_LIMIT;
      case "DEVICE_CLASS_REQUIRED": return Status.DEVICE_CLASS_REQUIRED;
      case "DEVICE_REVOKED": return Status.BLOCKED;
      case "SUBSCRIPTION_EXPIRED":
      case "SUBSCRIPTION_PAUSED":
      case "APP_NOT_ENTITLED":
        if (status == 403) return Status.EXPIRED;
        break;
      default:
        break;
    }
    return status == 403 || status == 409 || status == 426 ? Status.BLOCKED : Status.UNAVAILABLE;
  }

  Result completeAuthorization(DeviceAuthorization authorization) {
    long deadline = SystemClock.elapsedRealtime() + authorization.expiresInSeconds * 1000L;
    int intervalSeconds = Math.max(1, authorization.intervalSeconds);
    while (SystemClock.elapsedRealtime() < deadline) {
      try {
        JSONObject token = formRequest(
            IDENTITY_BASE + "/oauth/token",
            new String[][] {
              {"grant_type", "urn:ietf:params:oauth:grant-type:device_code"},
              {"client_id", CLIENT_ID},
              {"device_code", authorization.deviceCode},
            },
            false);
        StoredTokens stored = parseTokenResponse(token, null);
        writeTokens(stored);
        return verify();
      } catch (OAuthPendingException pending) {
        if ("slow_down".equals(pending.code)) intervalSeconds += 5;
        try {
          Thread.sleep(intervalSeconds * 1000L);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return new Result(Status.UNAVAILABLE);
        }
      } catch (Exception error) {
        return new Result(Status.UNAVAILABLE);
      }
    }
    return new Result(Status.UNAVAILABLE);
  }

  Result verify() {
    try {
      StoredTokens tokens = readTokens();
      if (tokens == null) return new Result(Status.RECOVERY);
      tokens = ensureUsable(tokens);
      if (tokens == null) return new Result(Status.RECOVERY);

      long startedAt = SystemClock.elapsedRealtime();
      long installed = appBuild();
      Response response = apiRequest("/v1/bootstrap", tokens.accessToken, installed);
      if (response.status == 401) {
        tokens = refresh(tokens);
        if (tokens == null) return new Result(Status.RECOVERY);
        response = apiRequest("/v1/bootstrap", tokens.accessToken, installed);
      }
      return bootstrapResult(response, installed, startedAt, SystemClock.elapsedRealtime());
    } catch (Exception ignored) {
      // Keep the saved refresh token when Hub is temporarily unavailable.
    }
    return new Result(Status.UNAVAILABLE);
  }

  static Result bootstrapResult(Response response, long installed, long startedAt, long now)
      throws org.json.JSONException {
    if (response.status != 200) {
      Status denied = deniedStatus(response.status, response.errorCode());
      return denied == Status.UPDATE_REQUIRED
          ? new Result(denied, 0, 0, HubRelease.required(response.body)) : new Result(denied);
    }
    JSONObject subscription = response.body.getJSONObject("subscription");
    long seconds = subscription.getLong("remainingSeconds");
    if (!"ACTIVE".equals(subscription.getString("status"))
        || !response.body.getJSONObject("entitlements").getBoolean(PRODUCT)
        || response.body.getJSONObject("device").getBoolean("revoked")
        || seconds <= 0 || seconds > (Long.MAX_VALUE - startedAt) / 1000L) {
      return new Result(Status.EXPIRED);
    }
    long deadline = startedAt + seconds * 1000L;
    if (deadline <= now) return new Result(Status.EXPIRED);
    HubRelease release = new HubRelease(response.body.optJSONObject("app"), installed, false);
    if (release.required) return new Result(Status.UPDATE_REQUIRED, 0, 0, release);
    return new Result(Status.ACTIVE, deadline, recheckIntervalMillis(response.body), release);
  }

  private StoredTokens ensureUsable(StoredTokens tokens) throws Exception {
    long nowSeconds = System.currentTimeMillis() / 1000L;
    if (tokens.expiresAtEpochSeconds > nowSeconds + 30) return tokens;
    return refresh(tokens);
  }

  private StoredTokens refresh(StoredTokens previous) throws Exception {
    try {
      JSONObject response = formRequest(
          IDENTITY_BASE + "/oauth/token",
          new String[][] {
            {"grant_type", "refresh_token"},
            {"client_id", CLIENT_ID},
            {"refresh_token", previous.refreshToken},
          },
          false);
      StoredTokens refreshed = parseTokenResponse(response, previous.refreshToken);
      writeTokens(refreshed);
      return refreshed;
    } catch (OAuthInvalidGrantException invalid) {
      sessionFile.delete();
      return null;
    }
  }

  private StoredTokens parseTokenResponse(JSONObject json, String previousRefreshToken)
      throws Exception {
    String tokenType = json.getString("token_type");
    if (!"Bearer".equalsIgnoreCase(tokenType)) {
      throw new GeneralSecurityException("Unsupported OAuth token type");
    }
    String accessToken = json.getString("access_token");
    String refreshToken = json.optString("refresh_token", previousRefreshToken);
    if (refreshToken == null || refreshToken.isEmpty()) {
      throw new GeneralSecurityException("Missing OAuth refresh token");
    }
    long expiresIn = json.getLong("expires_in");
    if (expiresIn <= 0) throw new GeneralSecurityException("Invalid OAuth token lifetime");
    String scope = json.optString("scope", OAUTH_SCOPE);
    if (!containsScope(scope, "app:bootstrap")) {
      throw new GeneralSecurityException("Missing app:bootstrap scope");
    }
    return new StoredTokens(
        accessToken,
        refreshToken,
        System.currentTimeMillis() / 1000L + expiresIn);
  }

  private static boolean containsScope(String scopes, String expected) {
    for (String scope : scopes.trim().split("\\s+")) {
      if (expected.equals(scope)) return true;
    }
    return false;
  }

  private JSONObject formRequest(String url, String[][] fields, boolean includeDeviceInfo)
      throws Exception {
    HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
    try {
      connection.setRequestMethod("POST");
      connection.setInstanceFollowRedirects(false);
      connection.setConnectTimeout(8000);
      connection.setReadTimeout(8000);
      connection.setUseCaches(false);
      connection.setDoOutput(true);
      connection.setRequestProperty("Accept", "application/json");
      connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
      if (includeDeviceInfo) {
        connection.setRequestProperty("x-isinnet-installation-id", installationId());
        connection.setRequestProperty("x-isinnet-device-platform", "ANDROID_TV");
        connection.setRequestProperty(
            "x-isinnet-device-name",
            (Build.MANUFACTURER + " " + Build.MODEL).trim());
      }

      StringBuilder encoded = new StringBuilder();
      for (String[] field : fields) {
        if (encoded.length() > 0) encoded.append('&');
        encoded.append(URLEncoder.encode(field[0], "UTF-8"));
        encoded.append('=');
        encoded.append(URLEncoder.encode(field[1], "UTF-8"));
      }
      byte[] body = encoded.toString().getBytes(StandardCharsets.UTF_8);
      connection.setFixedLengthStreamingMode(body.length);
      try (OutputStream output = connection.getOutputStream()) {
        output.write(body);
      }

      int status = connection.getResponseCode();
      JSONObject json = readJson(connection, status);
      if (status >= 200 && status < 300) return json;
      String oauthError = json.optString("error");
      if ("authorization_pending".equals(oauthError) || "slow_down".equals(oauthError)) {
        throw new OAuthPendingException(oauthError);
      }
      if ("invalid_grant".equals(oauthError) || "invalid_token".equals(oauthError)) {
        throw new OAuthInvalidGrantException();
      }
      throw new java.io.IOException("OAuth request failed: HTTP " + status);
    } finally {
      connection.disconnect();
    }
  }

  private Response apiRequest(String path, String token, long installed) throws Exception {
    HttpURLConnection connection =
        (HttpURLConnection) URI.create(API_BASE + path).toURL().openConnection();
    try {
      connection.setRequestMethod("GET");
      connection.setInstanceFollowRedirects(false);
      connection.setConnectTimeout(8000);
      connection.setReadTimeout(8000);
      connection.setUseCaches(false);
      connection.setRequestProperty("Accept", "application/json");
      connection.setRequestProperty("Authorization", "Bearer " + token);
      connection.setRequestProperty("X-Isinnet-App-Build", Long.toString(installed));
      int status = connection.getResponseCode();
      return new Response(status, readJson(connection, status));
    } finally {
      connection.disconnect();
    }
  }

  private static JSONObject readJson(HttpURLConnection connection, int status) throws Exception {
    InputStream input = status < 400 ? connection.getInputStream() : connection.getErrorStream();
    if (input == null) return new JSONObject();
    try (InputStream stream = input) {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      byte[] buffer = new byte[2048];
      int count;
      while ((count = stream.read(buffer)) != -1) {
        if (bytes.size() + count > 65536) throw new java.io.IOException("Hub response too large");
        bytes.write(buffer, 0, count);
      }
      return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
    }
  }

  private String installationId() {
    synchronized (IDENTITY_LOCK) {
      SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
      String existing = prefs.getString(INSTALLATION_ID, null);
      if (existing != null && !existing.isEmpty()) return existing;
      String created = UUID.randomUUID().toString();
      if (!prefs.edit().putString(INSTALLATION_ID, created).commit()) {
        throw new IllegalStateException("Could not persist installation id");
      }
      return created;
    }
  }

  @SuppressWarnings("deprecation")
  private long appBuild() throws Exception {
    PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
    return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
  }

  private static long recheckIntervalMillis(JSONObject payload) {
    Object field = payload.opt("recheckAfterSeconds");
    if (field instanceof Number) {
      long value = ((Number) field).longValue();
      if (value > 0 && value <= 86400) return value * 1000L;
    }
    return DEFAULT_RECHECK_SECONDS * 1000L;
  }

  private static KeyStore keys() throws Exception {
    KeyStore store = KeyStore.getInstance("AndroidKeyStore");
    store.load(null);
    return store;
  }

  private StoredTokens readTokens() throws Exception {
    byte[] data;
    try {
      data = sessionFile.readFully();
    } catch (FileNotFoundException ignored) {
      return null;
    }
    if (data.length <= 12) return null;
    SecretKey key = (SecretKey) keys().getKey(KEY_ALIAS, null);
    if (key == null) return null;
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, 12));
      JSONObject json = new JSONObject(
          new String(cipher.doFinal(data, 12, data.length - 12), StandardCharsets.UTF_8));
      return new StoredTokens(
          json.getString("accessToken"),
          json.getString("refreshToken"),
          json.getLong("expiresAtEpochSeconds"));
    } catch (GeneralSecurityException error) {
      sessionFile.delete();
      return null;
    }
  }

  private void writeTokens(StoredTokens tokens) throws Exception {
    SecretKey key = (SecretKey) keys().getKey(KEY_ALIAS, null);
    if (key == null) {
      KeyGenerator generator =
          KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
      generator.init(new KeyGenParameterSpec.Builder(
          KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
          .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
          .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
          .build());
      key = generator.generateKey();
    }
    JSONObject json = new JSONObject()
        .put("accessToken", tokens.accessToken)
        .put("refreshToken", tokens.refreshToken)
        .put("expiresAtEpochSeconds", tokens.expiresAtEpochSeconds);
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.ENCRYPT_MODE, key);
    byte[] encrypted = cipher.doFinal(json.toString().getBytes(StandardCharsets.UTF_8));
    if (cipher.getIV().length != 12) throw new GeneralSecurityException("Unexpected IV size");
    FileOutputStream output = sessionFile.startWrite();
    try {
      output.write(cipher.getIV());
      output.write(encrypted);
      sessionFile.finishWrite(output);
    } catch (Exception error) {
      sessionFile.failWrite(output);
      throw error;
    }
  }

  static final class DeviceAuthorization {
    final String deviceCode;
    final String userCode;
    final int expiresInSeconds;
    final int intervalSeconds;
    final String verifier;
    final String challenge;

    DeviceAuthorization(
        String deviceCode,
        String userCode,
        int expiresInSeconds,
        int intervalSeconds,
        String verifier,
        String challenge) {
      this.deviceCode = deviceCode;
      this.userCode = userCode;
      this.expiresInSeconds = expiresInSeconds;
      this.intervalSeconds = intervalSeconds;
      this.verifier = verifier;
      this.challenge = challenge;
    }
  }

  static final class Result {
    final Status status;
    final long deadline;
    final long recheckAfterMillis;
    final HubRelease release;

    Result(Status status) {
      this(status, 0, 0, HubRelease.EMPTY);
    }

    Result(Status status, long deadline, long recheckAfterMillis, HubRelease release) {
      this.release = release;
      this.status = status;
      this.deadline = deadline;
      this.recheckAfterMillis = recheckAfterMillis;
    }
  }

  private static final class StoredTokens {
    final String accessToken;
    final String refreshToken;
    final long expiresAtEpochSeconds;

    StoredTokens(String accessToken, String refreshToken, long expiresAtEpochSeconds) {
      this.accessToken = accessToken;
      this.refreshToken = refreshToken;
      this.expiresAtEpochSeconds = expiresAtEpochSeconds;
    }
  }

  static final class Response {
    final int status;
    final JSONObject body;

    Response(int status, JSONObject body) {
      this.status = status;
      this.body = body;
    }

    String errorCode() {
      JSONObject error = body.optJSONObject("error");
      return error == null ? "" : error.optString("code");
    }
  }

  private static final class OAuthPendingException extends Exception {
    final String code;
    OAuthPendingException(String code) {
      this.code = code;
    }
  }

  private static final class OAuthInvalidGrantException extends Exception {}
}

