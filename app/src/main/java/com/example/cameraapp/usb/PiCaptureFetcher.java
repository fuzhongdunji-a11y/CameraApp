package com.example.cameraapp.usb;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;

/**
 * 装着カメラ（Pi）の microSD にある控え（~/captures/runNNNN）を、USB でスマホに取り込む。PC の pi_fetch と同じ役目。
 *
 * 流れ: start() で "L" を送る → 一覧（種類 6）からスマホにまだ揃っていない run を選ぶ →
 *       1 つずつ "F runNNNN" を送り、届いたファイル（種類 7）を baseDir/runNNNN/ に保存 → 終わり（種類 8）で次の run へ。
 * スマホに同じ枚数の写真がすでにある run は取り込まない（何度押しても増えた分だけ取り込む）。
 *
 * Android に依存しないので単体テストできる。メソッドは USB の受信スレッドと UI スレッドの両方から呼ばれるので synchronized。
 */
public class PiCaptureFetcher {

    public interface Listener {
        /** 進み具合（画面表示用） */
        void onProgress(String message);

        /** 全部終わった、または中止した。ok=false はエラー・中止 */
        void onFinished(boolean ok, String message);
    }

    /** 一覧の 1 行 */
    static final class RunInfo {
        final String name;
        final int jpgCount;

        RunInfo(String name, int jpgCount) {
            this.name = name;
            this.jpgCount = jpgCount;
        }
    }

    private final File baseDir;
    private final Consumer<String> sendCommand;
    private final Listener listener;

    private boolean active = false;
    private boolean waitingList = false;
    private final Deque<RunInfo> queue = new ArrayDeque<>();
    private RunInfo current;
    private int filesInRun = 0;
    private int totalFiles = 0;
    private int runsDone = 0;
    private int runsPlanned = 0;

    public PiCaptureFetcher(File baseDir, Consumer<String> sendCommand, Listener listener) {
        this.baseDir = baseDir;
        this.sendCommand = sendCommand;
        this.listener = listener;
    }

    public File getBaseDir() {
        return baseDir;
    }

    public synchronized boolean isActive() {
        return active;
    }

    public synchronized void start() {
        if (active) return;
        active = true;
        waitingList = true;
        queue.clear();
        current = null;
        totalFiles = 0;
        runsDone = 0;
        runsPlanned = 0;
        listener.onProgress("Pi の控えの一覧を問い合わせ中…");
        sendCommand.accept("L");
    }

    public synchronized void cancel(String reason) {
        if (!active) return;
        active = false;
        waitingList = false;
        queue.clear();
        current = null;
        listener.onFinished(false, reason);
    }

    /** 種類 6 */
    public synchronized void onRunList(String text) {
        if (!active || !waitingList) return;
        waitingList = false;
        for (RunInfo r : parseRunList(text)) {
            if (r.jpgCount <= 0) continue;
            if (countLocalJpg(r.name) >= r.jpgCount) continue; // すでに揃っている
            queue.add(r);
        }
        runsPlanned = queue.size();
        if (queue.isEmpty()) {
            active = false;
            listener.onFinished(true, "新しい写真はありません（すべて取り込み済み）");
            return;
        }
        next();
    }

    /** 種類 7 */
    public synchronized void onFile(String path, byte[] data) {
        if (!active || current == null) return;
        int slash = path.indexOf('/');
        if (slash <= 0 || !path.substring(0, slash).equals(current.name)) return; // 頼んでいない run
        File dir = new File(baseDir, current.name);
        File dst = new File(dir, path.substring(slash + 1));
        File tmp = new File(dir, dst.getName() + ".part");
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("フォルダを作れません: " + dir);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
            }
            if (dst.exists() && !dst.delete()) throw new IOException("上書きできません: " + dst);
            if (!tmp.renameTo(dst)) throw new IOException("保存できません: " + dst);
        } catch (IOException e) {
            tmp.delete();
            cancel("スマホに保存できませんでした: " + e.getMessage());
            return;
        }
        filesInRun++;
        totalFiles++;
        if (filesInRun % 10 == 0 || filesInRun == current.jpgCount) {
            listener.onProgress(String.format(java.util.Locale.getDefault(), "取り込み中 %s %d/%d枚（%d/%d フォルダ）",
                    current.name, Math.min(filesInRun, current.jpgCount), current.jpgCount, runsDone + 1, runsPlanned));
        }
    }

    /** 種類 8 */
    public synchronized void onFetchDone(String text) {
        if (!active || current == null) return;
        String[] parts = text.trim().split("\\s+", 3);
        if (parts.length == 0 || !parts[0].equals(current.name)) return;
        if (parts.length >= 2 && parts[1].equals("ERR")) {
            cancel("Pi 側のエラー（" + current.name + "）: " + (parts.length >= 3 ? parts[2] : ""));
            return;
        }
        runsDone++;
        current = null;
        next();
    }

    private void next() {
        current = queue.poll();
        if (current == null) {
            active = false;
            listener.onFinished(true, String.format(java.util.Locale.getDefault(),
                    "取り込み完了: %d フォルダ・%d ファイル", runsDone, totalFiles));
            return;
        }
        filesInRun = 0;
        listener.onProgress(String.format(java.util.Locale.getDefault(), "取り込み開始 %s（%d枚）", current.name, current.jpgCount));
        sendCommand.accept("F " + current.name);
    }

    int countLocalJpg(String run) {
        File[] files = new File(baseDir, run).listFiles((d, n) -> n.endsWith(".jpg"));
        return files == null ? 0 : files.length;
    }

    /** "run0013 247 25123456" の行を読む。形の合わない行は飛ばす */
    static List<RunInfo> parseRunList(String text) {
        List<RunInfo> out = new ArrayList<>();
        if (text == null) return out;
        for (String line : text.split("\\r?\\n")) {
            String[] p = line.trim().split("\\s+");
            if (p.length < 2 || !p[0].matches("run\\d{4,}")) continue;
            try {
                out.add(new RunInfo(p[0], Integer.parseInt(p[1])));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }
}
