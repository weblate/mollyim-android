package org.thoughtcrime.securesms.net;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import org.signal.core.util.AppForegroundObserver;
import org.signal.core.util.WebViewProxyGate;
import org.signal.core.util.eventbus.EventBus;
import org.signal.core.util.logging.Log;
import org.thoughtcrime.securesms.R;
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupNetworkPolicy;
import org.thoughtcrime.securesms.dependencies.AppDependencies;
import org.thoughtcrime.securesms.events.NetworkAvailableEvent;

import java.util.Objects;
import java.util.function.Consumer;

import info.guardianproject.netcipher.proxy.OrbotHelper;

public class NetworkManager {

  private static final String TAG = Log.tag(NetworkManager.class);

  private final Application application;
  private final OrbotHelper orbotHelper;

  private static final Object ORBOT_LOCK = new Object();
  private static final Object POLICY_LOCK = new Object();
  private static OrbotStatusCallback orbotStatusCallback;
  private static ProxyType proxyType = ProxyType.NONE;
  private static String proxySocksHost = SocksProxy.LOCAL_HOST;
  private static int proxySocksPort = SocksProxy.INVALID_PORT;
  private static int proxyOrbotPort = SocksProxy.INVALID_PORT;
  private static boolean webViewProxyInitialized;
  private static boolean unacknowledgedRouteChange;
  private static long proxyChoiceRevision;

  static void resetForTesting() {
    synchronized (POLICY_LOCK) {
      orbotStatusCallback = null;
      proxyType = ProxyType.NONE;
      proxySocksHost = SocksProxy.LOCAL_HOST;
      proxySocksPort = SocksProxy.INVALID_PORT;
      proxyOrbotPort = SocksProxy.INVALID_PORT;
      webViewProxyInitialized = false;
      unacknowledgedRouteChange = false;
      proxyChoiceRevision = 0;
    }
  }

  public enum ProxyApplyResult { APPLIED, UNCHANGED, SUPERSEDED }

  private NetworkManager(@NonNull Application application,
                         @NonNull OrbotHelper orbotHelper) {
    this.application    = application;
    this.orbotHelper    = orbotHelper;
  }

  @NonNull
  public static NetworkManager create(@NonNull Context context) {
    return new NetworkManager(AppDependencies.getApplication(), OrbotHelper.get(context));
  }

  public void setNetworkEnabled(boolean enabled) {
    synchronized (POLICY_LOCK) {
      if (Networking.isEnabled() != enabled) {
        BarkupNetworkPolicy.transition(() -> Networking.setEnabled(enabled));
      }
    }
    if (enabled) onNetworkEnabled();
  }

  public boolean isProxyEnabled() {
    synchronized (POLICY_LOCK) {
      return proxyType != ProxyType.NONE;
    }
  }

  public boolean isOrbotAvailable() {
    return orbotHelper.isTrustedOrbotInstalled();
  }

  public void setProxyChoice(ProxyType type) {
    synchronized (ORBOT_LOCK) {
      OrbotStatusCallback previous;
      OrbotStatusCallback callback = type == ProxyType.ORBOT ? new OrbotStatusCallback() : null;
      synchronized (POLICY_LOCK) {
        proxyChoiceRevision++;
        previous = orbotStatusCallback;
        orbotStatusCallback = callback;
        proxyOrbotPort = SocksProxy.INVALID_PORT;
        proxyType = type;
      }
      if (previous != null) previous.remove();
      if (callback != null && orbotHelper.init()) {
        if (!callback.isCurrent()) {
          callback.remove();
          return;
        }
        if (!orbotHelper.supportsStatusBroadcast()) {
          callback.setPort(OrbotHelper.DEFAULT_PROXY_SOCKS_PORT, false);
          return;
        }
        orbotHelper.addStatusCallback(callback);
        if (!callback.isCurrent()) {
          callback.remove();
          return;
        }
        orbotHelper.requestStart(application);
      }
    }
  }

  public void setProxySocksPort(int port) {
    synchronized (POLICY_LOCK) {
      proxyChoiceRevision++;
      proxySocksPort = port;
    }
  }

  public void setProxySocksHost(String host) {
    synchronized (POLICY_LOCK) {
      proxyChoiceRevision++;
      proxySocksHost = host;
    }
  }

  public String getDefaultProxySocksHost() {
    return OrbotHelper.DEFAULT_PROXY_HOST;
  }

  public int getDefaultProxySocksPort() {
    return OrbotHelper.DEFAULT_PROXY_SOCKS_PORT;
  }

  public boolean applyProxyConfig() {
    return applyProxyConfig(false, false) == ProxyApplyResult.APPLIED;
  }

  public ProxyApplyResult applyProxyConfig(boolean enableIfApplied, boolean enableIfUnchanged) {
    return applyProxyConfig(enableIfApplied, enableIfUnchanged, false);
  }

  private ProxyApplyResult applyProxyConfig(boolean enableIfApplied, boolean enableIfUnchanged, boolean reconcileOnly) {
    SocksProxy newProxy;
    long revision;
    synchronized (POLICY_LOCK) {
      revision = proxyChoiceRevision;
      if (proxyType == ProxyType.SOCKS5) {
        newProxy = new SocksProxy(proxySocksHost, proxySocksPort);
      } else if (proxyType == ProxyType.ORBOT) {
        newProxy = new SocksProxy(OrbotHelper.DEFAULT_PROXY_HOST, proxyOrbotPort);
      } else {
        newProxy = null;
      }
    }
    return configureProxy(newProxy, revision, enableIfApplied, enableIfUnchanged, reconcileOnly);
  }

  private ProxyApplyResult configureProxy(SocksProxy newProxy, long expectedRevision, boolean enableIfApplied, boolean enableIfUnchanged, boolean reconcileOnly) {
    while (true) {
      boolean postAvailable = false;
      boolean unchanged;
      boolean fastChange = false;
      synchronized (POLICY_LOCK) {
        if (expectedRevision != proxyChoiceRevision) return ProxyApplyResult.SUPERSEDED;
        unchanged = webViewProxyInitialized && !hasProxyChanged(Networking.getSocksProxy(), newProxy) && WebViewProxyGate.isReady();
        if (unchanged) {
          fastChange = !reconcileOnly && unacknowledgedRouteChange;
          if (fastChange && (enableIfApplied || Networking.isEnabled())) unacknowledgedRouteChange = false;
          if (!reconcileOnly && (fastChange ? enableIfApplied : enableIfUnchanged)) {
            if (!Networking.isEnabled()) BarkupNetworkPolicy.transition(() -> Networking.setEnabled(true));
            postAvailable = true;
          }
        }
      }
      if (unchanged) {
        if (postAvailable) onNetworkEnabled();
        return fastChange ? ProxyApplyResult.APPLIED : ProxyApplyResult.UNCHANGED;
      }
      long transition = WebViewProxyGate.beginTransition();
      Consumer<Runnable> operation;
      if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
        operation = completion -> {
          if (newProxy != null) {
            String newProxyUrl = newProxy.getUrl();
            if (newProxyUrl == null) {
              newProxyUrl = "socks://proxy.invalid";
            }
            final ProxyConfig proxyConfig = new ProxyConfig.Builder()
                                                           .addProxyRule(newProxyUrl)
                                                           .removeImplicitRules()
                                                           .build();
            ProxyController.getInstance().setProxyOverride(proxyConfig, Runnable::run, completion);
          } else {
            ProxyController.getInstance().clearProxyOverride(Runnable::run, completion);
          }
        };
      } else {
        operation = newProxy == null ? Runnable::run : null;
      }
      boolean stale;
      boolean committed = false;
      boolean[] routeChanged = { false };
      boolean[] enabled = { false };
      boolean[] effectiveChange = { false };
      synchronized (POLICY_LOCK) {
        stale = expectedRevision != proxyChoiceRevision;
        if (!stale) {
          committed = WebViewProxyGate.commitTransition(transition, () -> {
            routeChanged[0] = hasProxyChanged(Networking.getSocksProxy(), newProxy);
            if (routeChanged[0]) BarkupNetworkPolicy.transition(() -> Networking.setSocksProxy(newProxy));
            webViewProxyInitialized = true;
            if (reconcileOnly && routeChanged[0]) unacknowledgedRouteChange = true;
            effectiveChange[0] = routeChanged[0] || (!reconcileOnly && unacknowledgedRouteChange);
            if (!reconcileOnly && (enableIfApplied || Networking.isEnabled())) unacknowledgedRouteChange = false;
            if (!reconcileOnly && (effectiveChange[0] ? enableIfApplied : enableIfUnchanged)) {
              if (!Networking.isEnabled()) BarkupNetworkPolicy.transition(() -> Networking.setEnabled(true));
              enabled[0] = true;
            }
          }, operation);
        }
      }
      if (stale) {
        if (applyProxyConfig(false, false, true) == ProxyApplyResult.APPLIED && Networking.isEnabled()) AppDependencies.resetNetwork(true);
        return ProxyApplyResult.SUPERSEDED;
      }
      if (committed) {
        if (enabled[0]) onNetworkEnabled();
        return effectiveChange[0] ? ProxyApplyResult.APPLIED : ProxyApplyResult.UNCHANGED;
      }
    }
  }

  static private boolean hasProxyChanged(SocksProxy existingProxy, SocksProxy newProxy) {
    return !Objects.equals(existingProxy, newProxy);
  }

  final class OrbotStatusCallback extends OrbotHelper.SimpleStatusCallback {

    @Override
    public void onEnabled(Intent statusIntent) {
      Log.i(TAG, "[OrbotHelper] onEnabled");
      if (setPort(getSocksPort(statusIntent), true) && AppForegroundObserver.isForegrounded()) {
        Toast.makeText(application, R.string.ProxyManager_successfully_started_orbot, Toast.LENGTH_SHORT).show();
      }
      remove();
    }

    // Initial selection is applied by the caller. A later reply or timeout must update the live route.
    private boolean setPort(int socksPort, boolean applyNow) {
      long revision;
      synchronized (POLICY_LOCK) {
        if (orbotStatusCallback != this || proxyType != ProxyType.ORBOT) return false;
        orbotStatusCallback = null;
        if (proxyOrbotPort == socksPort) return false;
        proxyOrbotPort = socksPort;
        revision = ++proxyChoiceRevision;
      }
      if (applyNow) {
        new Handler(Looper.getMainLooper()).post(() -> {
          if (configureProxy(new SocksProxy(OrbotHelper.DEFAULT_PROXY_HOST, socksPort), revision, false, false, false) == ProxyApplyResult.APPLIED) {
            AppDependencies.resetNetwork(true);
          }
        });
      }
      return true;
    }

    @Override
    public void onStatusTimeout() {
      Log.i(TAG, "[OrbotHelper] onStatusTimeout");
      synchronized (ORBOT_LOCK) {
        if (!isCurrent() || !orbotHelper.init() || !isCurrent()) {
          remove();
        } else if (!orbotHelper.supportsStatusBroadcast()) {
          setPort(OrbotHelper.DEFAULT_PROXY_SOCKS_PORT, true);
          remove();
        } else {
          orbotHelper.requestStart(application);
        }
      }
    }

    private boolean isCurrent() {
      synchronized (POLICY_LOCK) {
        return orbotStatusCallback == this && proxyType == ProxyType.ORBOT;
      }
    }

    private void remove() {
      orbotHelper.removeStatusCallback(this);
    }

    private int getSocksPort(Intent status) {
      return status.getIntExtra(OrbotHelper.EXTRA_PROXY_PORT_SOCKS,
                                OrbotHelper.DEFAULT_PROXY_SOCKS_PORT);
    }
  }

  static private void onNetworkEnabled() {
    EventBus.getDefault().post(new NetworkAvailableEvent());
  }
}
