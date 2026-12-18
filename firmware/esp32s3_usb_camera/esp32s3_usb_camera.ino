/*
 * ESP32-S3 のカメラで撮った JPEG を、USB ケーブルでスマホ（CameraApp）に送り続けるスケッチ。
 *
 * ■ Arduino IDE の設定（ボード: arduino-esp32 2.x / 3.x）
 *   - ボード        : 使っている ESP32-S3 のボード（例: XIAO_ESP32S3 / ESP32S3 Dev Module）
 *   - USB CDC On Boot: Enabled   ← 必須。Serial がネイティブ USB になる
 *   - PSRAM         : OPI PSRAM（XIAO ESP32S3 Sense / Freenove ESP32-S3 WROOM CAM の場合）
 *
 * ■ 送るデータの形式（CameraApp の usb/JpegFrameParser.java と同じ）
 *   'E' 'S' 'P' 'J' + JPEG の長さ（4 バイト、リトルエンディアン）+ JPEG 本体
 *   Serial.print などで文字を送っても、アプリ側は読み飛ばすので問題ない。
 *
 * ■ スマホとのつなぎ方
 *   ESP32-S3 の「ネイティブ USB」側の USB-C ポートと、スマホを USB-C ケーブル（または OTG 変換）でつなぐ。
 *   USB ポートが 2 つあるボード（Freenove など）は「USB」と書かれた方。「COM」/「UART」側は不可。
 */
#include "esp_camera.h"

// ===== 使っているボードを 1 つだけ選ぶ =====
#define CAMERA_MODEL_XIAO_ESP32S3        // Seeed Studio XIAO ESP32S3 Sense
// #define CAMERA_MODEL_ESP32S3_EYE      // Freenove ESP32-S3 WROOM CAM / ESP32-S3-EYE

// 画像の大きさ（FRAMESIZE_QVGA=320x240, FRAMESIZE_VGA=640x480, FRAMESIZE_SVGA=800x600）
#define FRAME_SIZE      FRAMESIZE_VGA
// JPEG の画質（0〜63、小さいほど高画質・大きいファイル）
#define JPEG_QUALITY    12
// 1 枚送ったあとに待つ時間（ms）。0 にすると送れる限り送る（アプリ側の判別は毎秒 4 枚程度）
#define SEND_INTERVAL_MS 100

#if defined(CAMERA_MODEL_XIAO_ESP32S3)
#define PWDN_GPIO_NUM  -1
#define RESET_GPIO_NUM -1
#define XCLK_GPIO_NUM  10
#define SIOD_GPIO_NUM  40
#define SIOC_GPIO_NUM  39
#define Y9_GPIO_NUM    48
#define Y8_GPIO_NUM    11
#define Y7_GPIO_NUM    12
#define Y6_GPIO_NUM    14
#define Y5_GPIO_NUM    16
#define Y4_GPIO_NUM    18
#define Y3_GPIO_NUM    17
#define Y2_GPIO_NUM    15
#define VSYNC_GPIO_NUM 38
#define HREF_GPIO_NUM  47
#define PCLK_GPIO_NUM  13
#elif defined(CAMERA_MODEL_ESP32S3_EYE)
#define PWDN_GPIO_NUM  -1
#define RESET_GPIO_NUM -1
#define XCLK_GPIO_NUM  15
#define SIOD_GPIO_NUM  4
#define SIOC_GPIO_NUM  5
#define Y2_GPIO_NUM    11
#define Y3_GPIO_NUM    9
#define Y4_GPIO_NUM    8
#define Y5_GPIO_NUM    10
#define Y6_GPIO_NUM    12
#define Y7_GPIO_NUM    18
#define Y8_GPIO_NUM    17
#define Y9_GPIO_NUM    16
#define VSYNC_GPIO_NUM 6
#define HREF_GPIO_NUM  7
#define PCLK_GPIO_NUM  13
#else
#error "CAMERA_MODEL_... を 1 つ選んでください"
#endif

static bool cameraReady = false;

static bool initCamera() {
  camera_config_t config = {};
  config.ledc_channel = LEDC_CHANNEL_0;
  config.ledc_timer = LEDC_TIMER_0;
  config.pin_d0 = Y2_GPIO_NUM;
  config.pin_d1 = Y3_GPIO_NUM;
  config.pin_d2 = Y4_GPIO_NUM;
  config.pin_d3 = Y5_GPIO_NUM;
  config.pin_d4 = Y6_GPIO_NUM;
  config.pin_d5 = Y7_GPIO_NUM;
  config.pin_d6 = Y8_GPIO_NUM;
  config.pin_d7 = Y9_GPIO_NUM;
  config.pin_xclk = XCLK_GPIO_NUM;
  config.pin_pclk = PCLK_GPIO_NUM;
  config.pin_vsync = VSYNC_GPIO_NUM;
  config.pin_href = HREF_GPIO_NUM;
  config.pin_sccb_sda = SIOD_GPIO_NUM;
  config.pin_sccb_scl = SIOC_GPIO_NUM;
  config.pin_pwdn = PWDN_GPIO_NUM;
  config.pin_reset = RESET_GPIO_NUM;
  config.xclk_freq_hz = 20000000;
  config.pixel_format = PIXFORMAT_JPEG;
  config.frame_size = FRAME_SIZE;
  config.jpeg_quality = JPEG_QUALITY;
  config.grab_mode = CAMERA_GRAB_LATEST;   // 送信中に撮った古い画像は捨て、常に最新を送る
  if (psramFound()) {
    config.fb_location = CAMERA_FB_IN_PSRAM;
    config.fb_count = 2;
  } else {
    config.fb_location = CAMERA_FB_IN_DRAM;
    config.fb_count = 1;
    if (config.frame_size > FRAMESIZE_QVGA) config.frame_size = FRAMESIZE_QVGA;
  }
  return esp_camera_init(&config) == ESP_OK;
}

static void sendFrame(const uint8_t *buf, size_t len) {
  uint8_t header[8] = {
    'E', 'S', 'P', 'J',
    (uint8_t)(len & 0xFF), (uint8_t)((len >> 8) & 0xFF),
    (uint8_t)((len >> 16) & 0xFF), (uint8_t)((len >> 24) & 0xFF)
  };
  Serial.write(header, sizeof(header));
  // 一度に大きく書くと取りこぼす環境があるので 4KB ずつ送る
  // スマホ側が読んでいない状態が 1 秒続いたらこの画像はあきらめる（アプリは次の 'ESPJ' から読み直す）
  size_t sent = 0;
  unsigned long lastProgress = millis();
  while (sent < len) {
    size_t n = len - sent;
    if (n > 4096) n = 4096;
    size_t w = Serial.write(buf + sent, n);
    if (w > 0) {
      sent += w;
      lastProgress = millis();
    } else if (!Serial || millis() - lastProgress > 1000) {
      return;
    }
  }
}

void setup() {
  Serial.begin(115200);   // ネイティブ USB では速度の値は関係ない
  cameraReady = initCamera();
}

void loop() {
  if (!cameraReady) {
    Serial.println("camera init failed");   // アプリは読み飛ばす。シリアルモニタでの確認用
    delay(1000);
    return;
  }
  // スマホ（またはシリアルモニタ）がつながっていないときは撮らない
  if (!Serial) {
    delay(50);
    return;
  }
  camera_fb_t *fb = esp_camera_fb_get();
  if (!fb) {
    delay(10);
    return;
  }
  sendFrame(fb->buf, fb->len);
  esp_camera_fb_return(fb);
  if (SEND_INTERVAL_MS > 0) delay(SEND_INTERVAL_MS);
}
