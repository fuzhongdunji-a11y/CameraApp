# ESP32-S3 → スマホ USB 画像送信

`esp32s3_usb_camera/` は、ESP32-S3 のカメラ画像を USB ケーブルで CameraApp に送るスケッチです。
アプリ側の受信処理は `app/src/main/java/com/example/cameraapp/usb/` にあります。

## 試し方

1. Arduino IDE で `esp32s3_usb_camera.ino` を開き、先頭の `CAMERA_MODEL_...` を使っているボードに合わせる。
2. ツールメニューで **USB CDC On Boot: Enabled**、PSRAM: **OPI PSRAM** にして書き込む。
3. ESP32-S3 の**ネイティブ USB 側のポート**とスマホを USB-C ケーブル（または OTG 変換アダプタ）でつなぐ。
   - USB ポートが 2 つあるボードは「USB」側。「COM」「UART」側（CH340 などの変換チップ）には対応していません。
4. アプリで「作業開始」→ 区画を選んで撮影画面を開く。
   - ESP32 がつながっていれば自動で USB 入力になります。つながっていなければ「USB入力」ボタンを押す。
   - 初回は「USB の使用を許可しますか」と出るので許可する。
5. 画面上部に「USB受信中 ○枚/秒 640x480」と出て、ESP32 の画像が表示・判別されれば成功。
   - 「カメラに戻す」でスマホのカメラに戻ります。

## うまくいかないとき

| 表示 | 確認すること |
|---|---|
| USB機器が見つかりません | ネイティブ USB 側のポートか / ケーブルがデータ通信対応か / スマホが OTG に対応しているか |
| USB接続: 受信待ち のまま | USB CDC On Boot が Enabled か / シリアルモニタで `camera init failed` が出ていないか |
| 画像が回転している | ESP32 側でカメラの向きを変える（`sensor->set_vflip` / `set_hmirror`） |

Android Studio の Logcat でタグ `UsbCamera` を見ると、接続した機器の VID/PID が分かります。

## データの形式

1 枚ごとに `'E' 'S' 'P' 'J'` + JPEG の長さ（4 バイト、リトルエンディアン）+ JPEG 本体 を送ります。
既存のファームウェア（スイッチ・SD 保存など）に組み込む場合は、スケッチの `sendFrame()` をそのまま使えます。
