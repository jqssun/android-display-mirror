package io.github.jqssun.displaymirror.airplay;

import android.content.Context;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;
import io.github.jqssun.displaymirror.Pref;
import io.github.jqssun.displaymirror.State;
import io.github.jqssun.displaymirror.job.CreateVirtualDisplay;
import io.github.jqssun.displaymirror.job.StreamRenderer;
import io.github.jqssun.displaymirror.job.VirtualDisplayArgs;
import java.nio.ByteBuffer;
import java.util.List;

public class AirPlayEncoder {
  private static final String TAG = "AirPlayEncoder";
  private MediaCodec codec;
  private volatile VirtualDisplay virtualDisplay;
  private StreamRenderer pipeline;
  private volatile boolean running;
  private Thread encodeThread;
  private byte[] codecConfig;

  public int screenWidth;
  public int screenHeight;
  public int screenDpi;

  public boolean isRunning() {
    return running;
  }

  public void start(int width, int height, int fps) {
    if (running) return;
    running = true;

    try {
      if (width <= 0 || height <= 0) {
        Context ctx = State.getContext();
        if (ctx == null) {
          running = false;
          return;
        }
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE))
            .getDefaultDisplay()
            .getRealMetrics(dm);
        width = dm.widthPixels;
        height = dm.heightPixels;
      }
      screenWidth = width;
      screenHeight = height;
      screenDpi = 160;

      List<String> encoders = EncoderDiscovery.encoders();
      String selected = Pref.getAirPlayEncoder();
      if (!selected.isEmpty()) {
        if (encoders.contains(selected)) {
          // explicit choice goes first, the remaining encoders are kept as fallback
          encoders.remove(selected);
          encoders.add(0, selected);
        } else {
          State.log("AirPlay encoder unavailable: " + selected + ", using automatic");
        }
      }
      State.log(
          "AirPlay encoders: "
              + encoders
              + " (selected: "
              + (selected.isEmpty() ? "automatic" : selected)
              + ")");
      if (encoders.isEmpty()) {
        State.log("AirPlay encoder failed: no AVC encoder with Surface input");
        running = false;
        return;
      }

      boolean airplay1 = Pref.getAirPlay1Mode();
      boolean rotate = Pref.getRotateWithContent();
      boolean crop = Pref.getCropBlackBorders();
      // createForStream consumes State's projection slot; keep it for the next candidate
      MediaProjection projection = State.getMediaProjection();
      Exception lastError = null;

      for (String name : encoders) {
        // KEY_LOW_LATENCY is documented for decoders; some encoders reject it at configure()
        for (int variant = 0; variant < 2; variant++) {
          MediaCodec mc = null;
          String stage = "createByCodecName";
          try {
            mc = MediaCodec.createByCodecName(name);
            stage = "configure";
            mc.configure(
                _format(width, height, fps, airplay1, variant == 0),
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE);
            stage = "createInputSurface";
            Surface inputSurface = mc.createInputSurface();
            stage = "start";
            mc.start();
            codec = mc;
            mc = null;

            stage = "createVirtualDisplay";
            if (State.getMediaProjection() == null && projection != null) {
              State.setMediaProjection(projection);
            }
            boolean attached;
            if (CreateVirtualDisplay.streamMirrors() && (rotate || crop)) {
              pipeline =
                  new StreamRenderer(
                      new VirtualDisplayArgs(
                          "AirPlay", screenWidth, screenHeight, fps, screenDpi, false),
                      rotate,
                      crop,
                      inputSurface);
              pipeline.start(
                  (input, w, h) -> {
                    virtualDisplay =
                        CreateVirtualDisplay.createForStream(
                            new VirtualDisplayArgs("AirPlay", w, h, fps, screenDpi, false), input);
                    if (virtualDisplay == null) {
                      State.log("AirPlay: failed to create virtual display");
                      AirPlayState.clearTouchTarget();
                    } else {
                      AirPlayState.setTouchTarget(
                          virtualDisplay.getDisplay().getDisplayId(), virtualDisplay.getSurface());
                    }
                    return virtualDisplay;
                  });
              // display creation continues on the render thread, as before
              attached = true;
            } else {
              virtualDisplay =
                  CreateVirtualDisplay.createForStream(
                      new VirtualDisplayArgs(
                          "AirPlay", screenWidth, screenHeight, fps, screenDpi, rotate),
                      inputSurface);
              attached = virtualDisplay != null;
              if (attached) {
                AirPlayState.setTouchTarget(
                    virtualDisplay.getDisplay().getDisplayId(), inputSurface);
              }
            }
            if (!attached) {
              // another format variant cannot change the display outcome
              _releaseCodec();
              break;
            }

            encodeThread = new Thread(this::_encodeLoop, "AirPlayEncode");
            encodeThread.start();
            State.log(
                "AirPlay encoder: "
                    + screenWidth
                    + "x"
                    + screenHeight
                    + " dpi="
                    + screenDpi
                    + " fps="
                    + fps
                    + " encoder="
                    + name
                    + (variant > 0 ? " (no low latency flag)" : ""));
            return;
          } catch (Exception e) {
            lastError = e;
            State.log(
                "AirPlay encoder attempt failed: "
                    + name
                    + " stage="
                    + stage
                    + " -> "
                    + e.getClass().getName()
                    + ": "
                    + e.getMessage());
            Log.e(TAG, "encoder attempt failed: " + name + " stage=" + stage, e);
            _release(mc);
            _releaseCodec();
            _releaseDisplay();
            if (pipeline != null) {
              pipeline.stop();
              pipeline = null;
            }
          }
        }
      }
      State.log(
          "AirPlay encoder failed: no usable encoder"
              + (lastError == null ? "" : "; last error: " + lastError.getMessage()));
      AirPlayState.clearTouchTarget();
      running = false;
    } catch (Exception e) {
      Log.e(TAG, "start failed", e);
      State.log("AirPlay encoder failed: " + e.getMessage());
      AirPlayState.clearTouchTarget();
      running = false;
    }
  }

  private static MediaFormat _format(
      int width, int height, int fps, boolean airplay1, boolean lowLatency) {
    MediaFormat format =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
    format.setInteger(MediaFormat.KEY_BIT_RATE, airplay1 ? 4_000_000 : 8_000_000);
    format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, airplay1 ? 1 : 3);
    format.setInteger(
        MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
    if (lowLatency && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
      format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
    }
    format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
    if (airplay1) {
      // baseline@4.0 is the only profile/level combo that clears
      // every known third-party decoder quirk. See AIRPIN.md.
      format.setInteger(
          MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
      format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4);
    }
    return format;
  }

  private static void _release(MediaCodec mc) {
    if (mc == null) {
      return;
    }
    try {
      mc.stop();
    } catch (Exception ignored) {
    }
    try {
      mc.release();
    } catch (Exception ignored) {
    }
  }

  private void _releaseCodec() {
    _release(codec);
    codec = null;
  }

  private void _releaseDisplay() {
    if (virtualDisplay != null) {
      try {
        virtualDisplay.release();
      } catch (Exception ignored) {
      }
      virtualDisplay = null;
    }
  }

  public void stop() {
    running = false;
    if (pipeline != null) {
      pipeline.stop();
      pipeline = null;
    }
    if (virtualDisplay != null) {
      virtualDisplay.release();
      virtualDisplay = null;
    }
    AirPlayState.clearTouchTarget();
    if (codec != null) {
      try {
        codec.stop();
      } catch (Exception ignored) {
      }
      try {
        codec.release();
      } catch (Exception ignored) {
      }
      codec = null;
    }
    if (encodeThread != null) {
      encodeThread.interrupt();
      encodeThread = null;
    }
    codecConfig = null;
  }

  private void _encodeLoop() {
    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    while (running) {
      try {
        int idx = codec.dequeueOutputBuffer(info, 100_000);
        if (idx < 0) continue;

        ByteBuffer buf = codec.getOutputBuffer(idx);
        if (buf == null) {
          codec.releaseOutputBuffer(idx, false);
          continue;
        }

        byte[] data = new byte[info.size];
        buf.position(info.offset);
        buf.get(data, 0, info.size);

        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
          codecConfig = data;
        } else {
          boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
          if (isKey && codecConfig != null) {
            byte[] combined = new byte[codecConfig.length + data.length];
            System.arraycopy(codecConfig, 0, combined, 0, codecConfig.length);
            System.arraycopy(data, 0, combined, codecConfig.length, data.length);
            AirPlayService.onNativeVideoFrame(combined, true);
          } else {
            AirPlayService.onNativeVideoFrame(data, isKey);
          }
        }

        codec.releaseOutputBuffer(idx, false);
      } catch (Exception e) {
        if (running) Log.e(TAG, "encode error", e);
      }
    }
  }
}
