// Copyright 2026 The Cobalt Authors. All Rights Reserved.
// Use of this source code is governed by a BSD-style license found in LICENSE.

package dev.cobalt.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** TV metadata only. Agent owns the signed APK, its verification and installation. */
final class HubRelease {
  static final HubRelease EMPTY = new HubRelease(null, 0, false);
  private static final long REMINDER_MILLIS = 24 * 60 * 60 * 1000L;

  final boolean required;
  final long build;
  final String version;
  final String notes;
  final List<Notice> notices;

  static final class Notice {
    final String kind;
    final String id;
    final String message;

    Notice(String kind, String id, String message) {
      this.kind = kind;
      this.id = id;
      this.message = message;
    }
  }

  static HubRelease required(JSONObject body) {
    JSONObject error = body.optJSONObject("error");
    JSONObject details = error == null ? null : error.optJSONObject("details");
    return new HubRelease(details == null ? null : details.optJSONObject("update"), 0, true);
  }

  HubRelease(JSONObject app, long installed, boolean forced) {
    required = forced || number(app, "minimumBuild") > installed;
    long latest = number(app, "latestBuild");
    build = latest > installed ? latest : 0;
    version = hasUpdate() ? text(app, "latestVersion", 40) : "";
    notes = hasUpdate() ? text(app, "releaseNotes", 3000) : "";
    notices = app == null || required
        ? Collections.emptyList() : parseNotices(app.optJSONArray("notices"));
  }

  boolean hasUpdate() {
    return required || build > 0;
  }

  boolean offerUpdate(long deferredBuild, long deferredAt, long now) {
    return required || (build > 0 && (deferredBuild != build || deferredAt <= 0
        || now < deferredAt || now - deferredAt >= REMINDER_MILLIS));
  }

  List<Notice> unread(Map<String, ?> seen) {
    List<Notice> result = new ArrayList<>();
    for (Notice notice : notices) {
      if (!notice.id.equals(seen.get(notice.kind))) result.add(notice);
    }
    return result;
  }

  private static List<Notice> parseNotices(JSONArray items) {
    if (items == null) return Collections.emptyList();
    List<Notice> result = new ArrayList<>();
    Set<String> kinds = new HashSet<>();
    Set<String> ids = new HashSet<>();
    // Hub stores one current message per platform and category.
    for (int i = 0; i < items.length() && result.size() < 3; ++i) {
      JSONObject item = items.optJSONObject(i);
      if (!"ANDROID_TV".equals(text(item, "platform", 32))) continue;
      String kind = text(item, "kind", 16);
      if (!"content".equals(kind) && !"news".equals(kind) && !"updates".equals(kind)) continue;
      String id = text(item, "id", 128);
      String message = text(item, "message", 700);
      if (id.isEmpty() || message.isEmpty() || kinds.contains(kind) || !ids.add(id)) continue;
      kinds.add(kind);
      result.add(new Notice(kind, id, message));
    }
    return Collections.unmodifiableList(result);
  }

  private static String text(JSONObject object, String key, int limit) {
    Object value = object == null ? null : object.opt(key);
    if (!(value instanceof String)) return "";
    String s = ((String) value).trim();
    return s.length() <= limit ? s : "";
  }

  private static long number(JSONObject object, String key) {
    Object value = object == null ? null : object.opt(key);
    if (!(value instanceof Integer || value instanceof Long)) return 0;
    long n = ((Number) value).longValue();
    return n > 0 && n <= Integer.MAX_VALUE ? n : 0;
  }
}
