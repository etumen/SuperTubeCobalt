// Copyright 2026 The Cobalt Authors. All Rights Reserved.
// Use of this source code is governed by a BSD-style license found in LICENSE.

package dev.cobalt.app;

import android.app.Activity;
import android.app.SearchManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class SuperTubeMembershipActivity extends Activity {
  private static final int REQUEST_HANDOFF = 2305;
  private static final List<String> VIDEO_HOSTS =
      Arrays.asList("youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be");

  private final ExecutorService executor = Executors.newSingleThreadExecutor();
  private final Handler handler = new Handler(Looper.getMainLooper());
  private HubMembership membership;
  private TextView title;
  private Button retry;
  private Button openAgent;
  private Button proceed;
  private ScrollView details;
  private TextView message;
  private SharedPreferences notices;
  private boolean busy;
  private boolean visible;
  private boolean recoverWhenPolling;
  private HubMembership.DeviceAuthorization pendingAuthorization;
  private boolean pendingLegacyHandoff;
  private HubMembership.DeviceAuthorization pendingLegacyRetry;
  private final Runnable poll = () -> verify(recoverWhenPolling);

  @Override
  public void onCreate(Bundle savedState) {
    super.onCreate(savedState);
    membership = new HubMembership(this);

    LinearLayout layout = new LinearLayout(this);
    layout.setOrientation(LinearLayout.VERTICAL);
    layout.setGravity(Gravity.CENTER);
    layout.setBackgroundColor(Color.rgb(9, 9, 12));
    int padding = Math.round(24 * getResources().getDisplayMetrics().density);
    layout.setPadding(padding, padding, padding, padding);

    title = new TextView(this);
    title.setTextColor(Color.WHITE);
    title.setTextSize(24);
    title.setGravity(Gravity.CENTER);
    title.setText("SuperTube üyeliğiniz kontrol ediliyor.");
    layout.addView(title);

    notices = getSharedPreferences("supertube_release_notices", MODE_PRIVATE);
    details = new ScrollView(this);
    message = new TextView(this);
    message.setTextSize(18);
    message.setTextColor(Color.LTGRAY);
    message.setPadding(padding, padding / 2, padding, padding / 2);
    details.addView(message);
    details.setVisibility(View.GONE);
    layout.addView(details, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

    LinearLayout actions = new LinearLayout(this);
    actions.setGravity(Gravity.CENTER);
    openAgent = new Button(this);
    openAgent.setText("IŞINNET Agent'ı aç");
    openAgent.setVisibility(View.GONE);
    openAgent.setOnClickListener(view -> {
      try {
        startActivity(HubMembership.agentHome());
      } catch (android.content.ActivityNotFoundException | SecurityException error) {
        Toast.makeText(this, "IŞINNET Agent açılamadı.", Toast.LENGTH_LONG).show();
      }
    });
    actions.addView(openAgent);
    proceed = new Button(this);
    proceed.setVisibility(View.GONE);
    actions.addView(proceed);

    retry = new Button(this);
    retry.setText("Tekrar Dene");
    retry.setOnClickListener(view -> verify(true));
    retry.setVisibility(View.GONE);
    actions.addView(retry);
    layout.addView(actions);

    setContentView(layout);
    verify(true);
  }

  @Override
  protected void onStart() {
    super.onStart();
    visible = true;
    if (pendingLegacyRetry != null) {
      HubMembership.DeviceAuthorization authorization = pendingLegacyRetry;
      pendingLegacyRetry = null;
      launchHandoff(authorization, true);
    } else if (!busy) {
      verify(true);
    }
  }

  @Override
  protected void onStop() {
    visible = false;
    handler.removeCallbacks(poll);
    super.onStop();
  }

  private void verify(boolean allowHandoff) {
    if (busy) return;
    busy = true;
    title.setText("SuperTube üyeliğiniz kontrol ediliyor.");
    details.setVisibility(View.GONE);
    openAgent.setVisibility(View.GONE);
    proceed.setVisibility(View.GONE);
    proceed.setOnClickListener(null);
    retry.setEnabled(false);
    retry.setVisibility(View.GONE);
    handler.removeCallbacks(poll);
    executor.execute(() -> {
      HubMembership.Result result = membership.verify();
      runOnUiThread(() -> onResult(result, allowHandoff));
    });
  }

  private void beginAgentApproval() {
    title.setText("IŞINNET Agent üzerinden SuperTube etkinleştiriliyor.");
    executor.execute(() -> {
      try {
        HubMembership.DeviceAuthorization authorization = membership.beginAuthorization();
        boolean legacy = !membership.supportsTicketHandoff();
        runOnUiThread(() -> launchHandoff(authorization, legacy));
      } catch (Exception error) {
        runOnUiThread(() -> {
          busy = false;
          showUnavailable();
        });
      }
    });
  }

  private void launchHandoff(HubMembership.DeviceAuthorization authorization, boolean legacy) {
    if (isFinishing() || isDestroyed()) return;
    if (!visible) {
      if (legacy) pendingLegacyRetry = authorization;
      else busy = false;
      return;
    }
    pendingAuthorization = authorization;
    pendingLegacyHandoff = legacy;
    try {
      startActivityForResult(HubMembership.handoffRequest(authorization, legacy), REQUEST_HANDOFF);
    } catch (android.content.ActivityNotFoundException error) {
      pendingAuthorization = null;
      if (!legacy) {
        launchHandoff(authorization, true);
      } else {
        busy = false;
        showUnavailable();
      }
    } catch (SecurityException error) {
      pendingAuthorization = null;
      busy = false;
      showUnavailable();
    }
  }

  private void onResult(HubMembership.Result result, boolean allowHandoff) {
    if (isFinishing() || isDestroyed()) return;

    if (result.status == HubMembership.Status.RECOVERY && allowHandoff && visible) {
      beginAgentApproval();
      return;
    }

    busy = false;
    if (result.status == HubMembership.Status.ACTIVE) {
      if (!visible) return;
      showRelease(result, false);
      return;
    }
    if (result.status == HubMembership.Status.UPDATE_REQUIRED) {
      HubMembership.clearLease();
      showRelease(result, true);
      return;
    }

    recoverWhenPolling = result.status == HubMembership.Status.EXPIRED;
    switch (result.status) {
      case EXPIRED:
        title.setText("SuperTube üyeliğiniz sona erdi.");
        break;
      case DEVICE_LIMIT:
        title.setText("Cihaz kotanız dolu. IŞINNET Agent > Ayarlar > Cihaz kotası ve değiştirme.");
        break;
      case DEVICE_CLASS_LIMIT:
        title.setText("Bu cihaz türünün kotası dolu. IŞINNET Agent > Ayarlar > Cihaz kotası ve değiştirme.");
        break;
      case DEVICE_CLASS_REQUIRED:
        title.setText("Cihaz türü doğrulanmalı. IŞINNET Agent > Ayarlar > Cihaz kotası ve değiştirme.");
        break;
      case BLOCKED:
        title.setText("Bu cihazda SuperTube erişimi doğrulanamadı.");
        break;
      default:
        title.setText("Bağlantı kurulamadı. Daha sonra tekrar deneyin.");
        break;
    }
    retry.setVisibility(View.VISIBLE);
    retry.setEnabled(true);
    retry.requestFocus();
    if (visible) handler.postDelayed(poll, 30000);
  }

  private void showRelease(HubMembership.Result result, boolean required) {
    HubRelease release = result.release;
    boolean update = required || release.offerUpdate(notices.getLong("deferredBuild", 0),
        notices.getLong("deferredAt", 0), System.currentTimeMillis());
    List<HubRelease.Notice> unread = release.unread(notices.getAll());
    if (!update && unread.isEmpty()) {
      play(result);
      return;
    }

    StringBuilder body = new StringBuilder();
    if (update) {
      title.setText(required ? "SuperTube güncellemesi gerekli" : "Yeni SuperTube sürümü");
      if (!release.version.isEmpty()) body.append("SuperTube ").append(release.version).append("\n");
      body.append("Güncellemeyi IŞINNET Agent üzerinden yükleyin.");
      if (!release.notes.isEmpty()) body.append("\n\n").append(release.notes);
      openAgent.setVisibility(View.VISIBLE);
    } else {
      title.setText("SuperTube bildirimleri");
    }
    for (HubRelease.Notice notice : unread) {
      if (body.length() > 0) body.append("\n\n");
      switch (notice.kind) {
        case "content": body.append("Yeni içerik"); break;
        case "updates": body.append("Güncelleme"); break;
        default: body.append("Duyuru"); break;
      }
      body.append("\n").append(notice.message);
    }
    message.setText(body.toString());
    details.scrollTo(0, 0);
    details.setVisibility(View.VISIBLE);
    if (required) {
      retry.setVisibility(View.VISIBLE);
      retry.setEnabled(true);
      openAgent.requestFocus();
      return;
    }

    // Record only acknowledged notices. Never persist a lease or an update exemption.
    proceed.setText(update ? "Daha sonra" : "Devam et");
    proceed.setVisibility(View.VISIBLE);
    proceed.setOnClickListener(view -> {
      if (busy || !visible || isFinishing()) return;
      SharedPreferences.Editor editor = notices.edit();
      for (HubRelease.Notice notice : unread) editor.putString(notice.kind, notice.id);
      if (update) {
        editor.putLong("deferredBuild", release.build);
        editor.putLong("deferredAt", System.currentTimeMillis());
      }
      editor.apply();
      // A long read may outlive the original lease or a change of policy.
      verify(false);
    });
    proceed.requestFocus();
  }

  private void play(HubMembership.Result result) {
    if (!visible || result.status != HubMembership.Status.ACTIVE) return;
    HubMembership.useLease(result);
    startActivity(playbackIntent());
    finish();
  }

  private void showUnavailable() {
    if (isFinishing() || isDestroyed()) return;
    title.setText("IŞINNET Agent veya Hub bağlantısı kurulamadı.");
    retry.setVisibility(View.VISIBLE);
    retry.setEnabled(true);
    retry.requestFocus();
  }

  @Override
  @SuppressWarnings("deprecation")
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode != REQUEST_HANDOFF) return;

    HubMembership.DeviceAuthorization authorization = pendingAuthorization;
    boolean legacy = pendingLegacyHandoff;
    pendingAuthorization = null;
    if (authorization == null) {
      busy = false;
      showUnavailable();
      return;
    }
    if (resultCode != RESULT_OK) {
      String code = data == null ? "" : data.getStringExtra("errorCode");
      if (!legacy && "HANDOFF_UNSUPPORTED".equals(code)) {
        launchHandoff(authorization, true);
      } else if (code != null && !code.isEmpty()) {
        onResult(new HubMembership.Result(HubMembership.deniedStatus(403, code)), false);
      } else {
        busy = false;
        showUnavailable();
      }
      return;
    }

    String ticket = data == null ? null : data.getStringExtra("handoffTicket");
    title.setText("SuperTube oturumu hazırlanıyor.");
    executor.execute(() -> {
      try {
        if (!legacy) {
          HubMembership.Response reply = membership.redeemTicket(authorization, ticket);
          if (HubMembership.ticketRouteUnavailable(reply.status, reply.errorCode())) {
            runOnUiThread(() -> launchHandoff(authorization, true));
            return;
          }
          if (reply.status != 204) {
            HubMembership.Result denied = new HubMembership.Result(
                HubMembership.deniedStatus(reply.status, reply.errorCode()));
            runOnUiThread(() -> onResult(denied, false));
            return;
          }
        }
        HubMembership.Result result = membership.completeAuthorization(authorization);
        runOnUiThread(() -> onResult(result, false));
      } catch (Exception error) {
        runOnUiThread(() -> {
          busy = false;
          showUnavailable();
        });
      }
    });
  }

  private Intent playbackIntent() {
    Intent source = getIntent();
    Intent target = new Intent(Intent.ACTION_MAIN).setClass(this, MainActivity.class);
    if (source == null) return target;

    Uri uri = source.getData();
    if (Intent.ACTION_VIEW.equals(source.getAction()) && uri != null
        && VIDEO_HOSTS.contains(uri.getHost())
        && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) {
      return target.setAction(Intent.ACTION_VIEW).setData(uri);
    }
    if (MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH.equals(source.getAction())) {
      return target.setAction(source.getAction())
          .putExtra(SearchManager.QUERY, source.getStringExtra(SearchManager.QUERY));
    }
    return target;
  }

  @Override
  protected void onDestroy() {
    handler.removeCallbacksAndMessages(null);
    executor.shutdownNow();
    super.onDestroy();
  }
}

