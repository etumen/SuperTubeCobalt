// Copyright 2026 The Cobalt Authors. All Rights Reserved.
// Use of this source code is governed by a BSD-style license found in LICENSE.

package dev.cobalt.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public final class HubMembershipTest {
  @Test
  public void separatesRegistrationDenials() {
    assertEquals(HubMembership.Status.DEVICE_LIMIT,
        HubMembership.deniedStatus(409, "DEVICE_LIMIT_REACHED"));
    assertEquals(HubMembership.Status.DEVICE_CLASS_LIMIT,
        HubMembership.deniedStatus(409, "DEVICE_CLASS_LIMIT_REACHED"));
    assertEquals(HubMembership.Status.DEVICE_CLASS_REQUIRED,
        HubMembership.deniedStatus(409, "DEVICE_CLASS_REQUIRED"));
    assertEquals(HubMembership.Status.BLOCKED,
        HubMembership.deniedStatus(403, "DEVICE_REVOKED"));
  }

  @Test
  public void fallsBackOnlyWhenHubTicketRouteIsUnavailable() {
    assertTrue(HubMembership.ticketRouteUnavailable(404, ""));
    assertTrue(HubMembership.ticketRouteUnavailable(404, "NOT_FOUND"));
    assertFalse(HubMembership.ticketRouteUnavailable(404, "DEVICE_NOT_FOUND"));
    assertFalse(HubMembership.ticketRouteUnavailable(401, "SESSION_REAUTH_REQUIRED"));
    assertFalse(HubMembership.ticketRouteUnavailable(403, "DEVICE_REVOKED"));
    assertFalse(HubMembership.ticketRouteUnavailable(429, "RATE_LIMITED"));
  }

  private JSONObject active() throws Exception {
    return new JSONObject()
        .put("subscription", new JSONObject().put("status", "ACTIVE").put("remainingSeconds", 120))
        .put("entitlements", new JSONObject().put("SUPERTUBE", true))
        .put("device", new JSONObject().put("revoked", false));
  }

  private HubMembership.Result parse(int status, JSONObject body) throws Exception {
    return HubMembership.bootstrapResult(new HubMembership.Response(status, body), 207, 100, 500);
  }

  @Test
  public void oldBootstrapKeepsExistingLease() throws Exception {
    HubMembership.Result result = parse(200, active().put("recheckAfterSeconds", 60));
    assertEquals(HubMembership.Status.ACTIVE, result.status);
    assertEquals(120100, result.deadline);
    assertEquals(60000, result.recheckAfterMillis);
    assertFalse(result.release.hasUpdate());
    assertTrue(result.release.notices.isEmpty());
  }

  @Test
  public void optionalUpdateDeferralDoesNotOverrideMinimum() throws Exception {
    JSONObject app = new JSONObject().put("latestBuild", 209).put("latestVersion", "2.0.9")
        .put("releaseNotes", "TV yenilikleri").put("minimumBuild", 207);
    HubMembership.Result result = parse(200, active().put("app", app));
    assertEquals(HubMembership.Status.ACTIVE, result.status);
    assertTrue(result.release.hasUpdate());
    assertEquals("TV yenilikleri", result.release.notes);
    assertTrue(result.release.offerUpdate(0, 0, 1000));
    assertFalse(result.release.offerUpdate(209, 1000, 2000));
    assertTrue(result.release.offerUpdate(209, 1000, 86401000));
    assertTrue(result.release.offerUpdate(208, 1000, 2000));
    app.put("minimumBuild", 208);
    result = parse(200, active().put("app", app));
    assertEquals(HubMembership.Status.UPDATE_REQUIRED, result.status);
    assertTrue(result.release.offerUpdate(209, 1000, 2000));
    assertEquals(0, result.deadline);
  }

  @Test
  public void mandatoryWorksWithOrWithoutHubNotes() throws Exception {
    JSONObject error = new JSONObject().put("code", "APP_VERSION_TOO_OLD");
    JSONObject body = new JSONObject().put("error", error);
    assertEquals(HubMembership.Status.UPDATE_REQUIRED, parse(426, body).status);
    error.put("details", new JSONObject().put("update", new JSONObject()
        .put("latestBuild", 208).put("latestVersion", "2.0.8").put("releaseNotes", "Gerekli")));
    HubMembership.Result result = parse(426, body);
    assertEquals(HubMembership.Status.UPDATE_REQUIRED, result.status);
    assertEquals("2.0.8", result.release.version);
    assertEquals("Gerekli", result.release.notes);
    assertEquals(0, result.deadline);
    assertEquals(HubMembership.Status.BLOCKED, parse(426, new JSONObject()).status);
    assertEquals(HubMembership.Status.UNAVAILABLE, parse(500, body).status);
  }

  @Test
  public void upgradeNeverGrantsAccess() throws Exception {
    JSONObject body = active().put("app", new JSONObject().put("latestBuild", 208));
    body.getJSONObject("device").put("revoked", true);
    assertEquals(HubMembership.Status.EXPIRED, parse(200, body).status);
    body.getJSONObject("device").put("revoked", false);
    body.getJSONObject("entitlements").put("SUPERTUBE", false);
    assertEquals(HubMembership.Status.EXPIRED, parse(200, body).status);
    body.getJSONObject("entitlements").put("SUPERTUBE", true);
    body.getJSONObject("subscription").put("status", "PAUSED");
    assertEquals(HubMembership.Status.EXPIRED, parse(200, body).status);
    assertEquals(HubMembership.Status.DEVICE_LIMIT, parse(409, new JSONObject().put("error",
        new JSONObject().put("code", "DEVICE_LIMIT_REACHED"))).status);
  }

  @Test
  public void ignoresStaleOrMalformedOptionalMetadata() throws Exception {
    for (Object build : new Object[] {206, 207, "209", 208.1, JSONObject.NULL}) {
      JSONObject app = new JSONObject().put("latestBuild", build).put("notices", "bad")
          .put("releaseNotes", JSONObject.NULL);
      HubMembership.Result result = parse(200, active().put("app", app));
      assertEquals(HubMembership.Status.ACTIVE, result.status);
      assertFalse(result.release.hasUpdate());
      assertTrue(result.release.notes.isEmpty());
    }
  }

  private JSONObject notice(String platform, String kind, String id) throws Exception {
    return new JSONObject().put("id", id).put("platform", platform).put("kind", kind)
        .put("message", "Yeni mesaj");
  }

  @Test
  public void noticesAreScopedDeduplicatedAndDismissible() throws Exception {
    JSONArray notices = new JSONArray().put(42).put(notice("ANDROID_PHONE", "news", "phone"))
        .put(notice("ANDROID_TV", "other", "unknown"))
        .put(notice("ANDROID_TV", "news", "a")).put(notice("ANDROID_TV", "news", "a"))
        .put(notice("ANDROID_TV", "content", "b")).put(notice("ANDROID_TV", "updates", "c"))
        .put(notice("ANDROID_TV", "updates", "d").put("message", "  "));
    JSONObject app = new JSONObject().put("notices", notices);
    HubRelease release = parse(200, active().put("app", app)).release;
    assertEquals(3, release.unread(Collections.emptyMap()).size());
    Map<String, String> seen = new HashMap<>();
    seen.put("news", "a");
    seen.put("updates", "c");
    assertEquals("b", release.unread(seen).get(0).id);
    assertEquals(1, release.unread(seen).size());
    seen.put("news", "previous");
    assertEquals(2, release.unread(seen).size());
    assertTrue(parse(200, active()).release.unread(seen).isEmpty());
  }
}
