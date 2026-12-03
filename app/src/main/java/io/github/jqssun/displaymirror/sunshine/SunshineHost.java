package io.github.jqssun.displaymirror.sunshine;

import android.content.Context;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;
import io.github.jqssun.displaymirror.Pref;
import io.github.jqssun.displaymirror.State;
import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;

public class SunshineHost {
  private static final String TAG = "SunshineHost";
  private static final long IP_SYNC_INTERVAL_MS = 3000;
  private static final String[] EXCLUDED_IFACE_PREFIXES = {
    "rmnet", "v4-rmnet", "r_rmnet", "ccmni", "pdp", "wwan", "clat", "seth", "epdg", "ims",
    "tun", "tap", "ppp", "wg", "dummy", "ifb", "sit", "ip6tnl", "ipsec", "gre"
  };
  private static volatile boolean running;

  public static boolean isRunning() {
    return running;
  }

  public static void start(Context context) {
    if (running) {
      State.log("Sunshine server already running");
      return;
    }
    running = true;

    Context appContext = context.getApplicationContext();
    String name = Pref.getSunshineDeviceName();
    SunshineServer.setSunshineName(name);
    updateHevcMode();

    new Thread(
            () -> {
              Map<String, JmDNS> dnsServers = new LinkedHashMap<>();
              Object dnsLock = new Object();
              try {
                SunshineServer.setFileStatePath(
                    appContext.getFilesDir().getAbsolutePath() + "/sunshine_state.json");
                writeCertAndKey(appContext);

                State.log("publishing Sunshine service name: " + name);
                synchronized (dnsLock) {
                  _syncJmDnsServers(appContext, dnsServers);
                  if (dnsServers.isEmpty()) {
                    State.log(
                        "no local or hotspot IP address found yet; Sunshine server still listening");
                  }
                }
                State.refreshMainActivity();

                Thread serverThread =
                    new Thread(
                        () -> {
                          try {
                            SunshineServer.start();
                          } catch (Throwable e) {
                            Log.e(TAG, "server thread quit", e);
                          } finally {
                            running = false;
                            synchronized (dnsLock) {
                              for (JmDNS server : dnsServers.values()) {
                                _closeQuietly(server);
                              }
                              dnsServers.clear();
                            }
                            State.refreshMainActivity();
                          }
                        },
                        "SunshineServer");
                serverThread.start();

                while (running) {
                  try {
                    Thread.sleep(IP_SYNC_INTERVAL_MS);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                  }
                  if (!running) {
                    break;
                  }
                  boolean changed;
                  synchronized (dnsLock) {
                    changed = _syncJmDnsServers(appContext, dnsServers);
                  }
                  if (changed) {
                    State.refreshMainActivity();
                  }
                }
              } catch (Exception e) {
                running = false;
                synchronized (dnsLock) {
                  for (JmDNS server : dnsServers.values()) {
                    _closeQuietly(server);
                  }
                  dnsServers.clear();
                }
                State.refreshMainActivity();
                Log.e(TAG, "Failed to initialize network service", e);
              }
            },
            "SunshineHostInit")
        .start();
  }

  private static boolean _syncJmDnsServers(Context context, Map<String, JmDNS> dnsServers) {
    Set<String> ips = getWifiIpAddresses(context);
    boolean changed = false;

    Iterator<Map.Entry<String, JmDNS>> it = dnsServers.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<String, JmDNS> entry = it.next();
      if (!ips.contains(entry.getKey())) {
        _closeQuietly(entry.getValue());
        it.remove();
        changed = true;
      }
    }

    for (String addr : ips) {
      if (dnsServers.containsKey(addr)) {
        continue;
      }
      try {
        JmDNS jmdns = JmDNS.create(InetAddress.getByName(addr));
        jmdns.registerService(
            ServiceInfo.create("_nvstream._tcp.local.", "Mirror", 47989, "Mirror"));
        dnsServers.put(addr, jmdns);
        Log.i(TAG, "JmDNS service registered, IP: " + addr);
        State.log("publishing Sunshine IP: " + addr);
        changed = true;
      } catch (Exception e) {
        Log.e(TAG, "Failed to register JmDNS service on IP " + addr, e);
      }
    }

    return changed;
  }

  private static void _closeQuietly(JmDNS server) {
    try {
      server.close();
    } catch (Exception ignored) {
    }
  }

  private static boolean _isExcludedInterface(String name, Set<String> excludedIfaces) {
    if (name == null || excludedIfaces.contains(name)) {
      return true;
    }
    String lower = name.toLowerCase(Locale.ROOT);
    for (String prefix : EXCLUDED_IFACE_PREFIXES) {
      if (lower.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  public static Set<String> getWifiIpAddresses(Context context) {
    Set<String> ips = new LinkedHashSet<>();
    Context appContext = context.getApplicationContext();

    WifiManager wifiManager = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
    if (wifiManager != null
        && wifiManager.isWifiEnabled()
        && wifiManager.getConnectionInfo() != null) {
      int ip = wifiManager.getConnectionInfo().getIpAddress();
      if (ip != 0) {
        byte[] bytes =
            new byte[] {
              (byte) (ip & 0xFF),
              (byte) (ip >> 8 & 0xFF),
              (byte) (ip >> 16 & 0xFF),
              (byte) (ip >> 24 & 0xFF)
            };
        try {
          ips.add(InetAddress.getByAddress(bytes).getHostAddress());
        } catch (UnknownHostException e) {
          Log.e(TAG, "Failed to get WiFi IP address", e);
        }
      }
    }

    Set<String> excludedIfaces = new HashSet<>();
    try {
      ConnectivityManager cm =
          (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
      if (cm != null) {
        for (Network network : cm.getAllNetworks()) {
          NetworkCapabilities nc = cm.getNetworkCapabilities(network);
          LinkProperties lp = cm.getLinkProperties(network);
          if (nc == null || lp == null) {
            continue;
          }
          if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
              || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            if (lp.getInterfaceName() != null) {
              excludedIfaces.add(lp.getInterfaceName());
            }
          } else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
              || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            for (LinkAddress la : lp.getLinkAddresses()) {
              InetAddress addr = la.getAddress();
              if (addr instanceof Inet4Address
                  && !addr.isLoopbackAddress()
                  && !addr.isLinkLocalAddress()) {
                ips.add(addr.getHostAddress());
              }
            }
          }
        }
      }
    } catch (RuntimeException e) {
      Log.w(TAG, "Failed to query ConnectivityManager addresses", e);
    }

    try {
      Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
      while (nis != null && nis.hasMoreElements()) {
        NetworkInterface ni = nis.nextElement();
        if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint() || ni.isVirtual()) {
          continue;
        }
        if (_isExcludedInterface(ni.getName(), excludedIfaces)) {
          continue;
        }
        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
          InetAddress addr = ia.getAddress();
          if (!(addr instanceof Inet4Address)) {
            continue;
          }
          if (addr.isLoopbackAddress()
              || addr.isLinkLocalAddress()
              || !addr.isSiteLocalAddress()) {
            continue;
          }
          ips.add(addr.getHostAddress());
        }
      }
    } catch (SocketException e) {
      Log.e(TAG, "Failed to get network interface IP addresses", e);
    }
    return ips;
  }

  // applies immediately, clients pick the codec on their next connection
  public static void updateHevcMode() {
    if (!Pref.getSunshineH265()) {
      State.log("H.265 disabled in settings, clients will use H.264");
      SunshineServer.setHevcSupported(false);
      return;
    }
    SunshineServer.setHevcSupported(_hasH265Encoder());
  }

  private static boolean _hasH265Encoder() {
    try {
      MediaCodecList codecList = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
      for (MediaCodecInfo codecInfo : codecList.getCodecInfos()) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !codecInfo.isHardwareAccelerated()) {
          continue;
        }
        if (!codecInfo.isEncoder()) continue;
        for (String type : codecInfo.getSupportedTypes()) {
          if (type.equalsIgnoreCase("video/hevc")) {
            return true;
          }
        }
      }
      State.log("device does not support H.265/HEVC encoding");
    } catch (Exception e) {
      State.log("error checking H.265 encoding support: " + e.getMessage());
    }
    return false;
  }

  private static void writeCertAndKey(Context context) {
    File certFile = new File(context.getFilesDir(), "cacert.pem");
    File keyFile = new File(context.getFilesDir(), "cakey.pem");
    if (certFile.exists() && keyFile.exists()) {
      SunshineServer.setCertPath(certFile.getAbsolutePath());
      SunshineServer.setPkeyPath(keyFile.getAbsolutePath());
      return;
    }
    try {
      java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("RSA");
      kpg.initialize(2048);
      java.security.KeyPair kp = kpg.generateKeyPair();
      javax.security.auth.x500.X500Principal dn =
          new javax.security.auth.x500.X500Principal("CN=Mirror");
      java.util.Date notBefore = new java.util.Date(System.currentTimeMillis() - 86400000L);
      java.util.Date notAfter =
          new java.util.Date(System.currentTimeMillis() + 20L * 365 * 86400000L);
      org.bouncycastle.cert.X509v3CertificateBuilder certBuilder =
          new org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(
              dn,
              java.math.BigInteger.valueOf(System.currentTimeMillis()),
              notBefore,
              notAfter,
              dn,
              kp.getPublic());
      org.bouncycastle.operator.ContentSigner signer =
          new org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256WithRSAEncryption")
              .build(kp.getPrivate());
      java.security.cert.X509Certificate cert =
          new org.bouncycastle.cert.jcajce.JcaX509CertificateConverter()
              .getCertificate(certBuilder.build(signer));
      String certPem =
          "-----BEGIN CERTIFICATE-----\n"
              + android.util.Base64.encodeToString(cert.getEncoded(), android.util.Base64.DEFAULT)
              + "-----END CERTIFICATE-----\n";
      // getEncoded() returns PKCS#8; OpenSSL accepts the PKCS#8 header too
      String keyPem =
          "-----BEGIN PRIVATE KEY-----\n"
              + android.util.Base64.encodeToString(
                  kp.getPrivate().getEncoded(), android.util.Base64.DEFAULT)
              + "-----END PRIVATE KEY-----\n";
      try (java.io.FileWriter w = new java.io.FileWriter(certFile)) {
        w.write(certPem);
      }
      try (java.io.FileWriter w = new java.io.FileWriter(keyFile)) {
        w.write(keyPem);
      }
      SunshineServer.setCertPath(certFile.getAbsolutePath());
      SunshineServer.setPkeyPath(keyFile.getAbsolutePath());
      Log.i(TAG, "Generated keypair: " + context.getFilesDir().getAbsolutePath());
    } catch (Exception e) {
      Log.e(TAG, "Failed to generate keypair", e);
    }
  }
}
