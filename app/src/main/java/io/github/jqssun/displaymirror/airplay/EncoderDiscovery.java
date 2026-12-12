package io.github.jqssun.displaymirror.airplay;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import io.github.jqssun.displaymirror.job.AndroidVersions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

// Encoders come from the device itself: the type's default is not usable on every phone.
public final class EncoderDiscovery {

  private EncoderDiscovery() {}

  // AVC encoders with Surface input, hardware first, discovery order preserved within a group.
  public static List<String> encoders() {
    List<MediaCodecInfo> found = new ArrayList<>();
    try {
      for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
        if (!info.isEncoder()) {
          continue;
        }
        for (String type : info.getSupportedTypes()) {
          if (!MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) {
            continue;
          }
          try {
            for (int color : info.getCapabilitiesForType(type).colorFormats) {
              if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) {
                found.add(info);
                break;
              }
            }
          } catch (Exception ignored) {
            // broken vendor entry: leave it out
          }
        }
      }
    } catch (Exception ignored) {
      // MediaCodecList is not expected to fail, but the UI must still come up
    }
    found.sort(Comparator.comparingInt(info -> isHardwareAccelerated(info) ? 0 : 1));
    List<String> names = new ArrayList<>();
    for (MediaCodecInfo info : found) {
      if (!names.contains(info.getName())) {
        names.add(info.getName());
      }
    }
    return names;
  }

  // isHardwareAccelerated() requires API 29; the prefix check also covers older devices
  private static boolean isHardwareAccelerated(MediaCodecInfo info) {
    if (Build.VERSION.SDK_INT >= AndroidVersions.API_29_ANDROID_10) {
      try {
        return info.isHardwareAccelerated();
      } catch (Exception ignored) {
      }
    }
    String name = info.getName().toLowerCase();
    return !(name.startsWith("omx.google.") || name.startsWith("c2.android."));
  }
}
