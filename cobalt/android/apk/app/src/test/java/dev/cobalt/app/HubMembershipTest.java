// Copyright 2026 The Cobalt Authors. All Rights Reserved.
// Use of this source code is governed by a BSD-style license found in LICENSE.

package dev.cobalt.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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
}
