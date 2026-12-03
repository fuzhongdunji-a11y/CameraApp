"""葉を輪郭で切り抜いた画像で、ピーマンの分類モデルを学習し直し、今のアプリの方法と正答率・見逃しを比べるスクリプト。

切り抜き方（2026-11-25 から。ML Kit は Nothing Phone (3a) で落ちたため MediaPipe に変更）:
    1. 葉の検出モデル（leaf_detector.tflite）で葉の枠を見つける（スコアの高い順に最大5枚）
    2. 枠の中心を「タップ位置」として MediaPipe の Interactive Segmenter（magic_touch.tflite）で葉の輪郭を取る
    3. 輪郭は枠の中だけを使う（隣の葉や株全体まで選ばれても枠の外は捨てる）。枠の中で葉の割合が 20% 未満なら
       切り抜き失敗として枠だけを使う
    MediaPipe は Python でも Android でも同じモデルで動くので、学習用の切り抜きはデスクトップで作る（スマホは不要）。
    アプリ側は app/.../inference/LeafCropper.java が同じ手順で切り抜く。

比べる切り抜き方（--variants）:
    subject_mask  葉1枚ずつ、輪郭の外を黒で塗る
    subject_box   葉1枚ずつ、検出の枠で切り出すだけ（背景は残る。今までの B と同じ形）
    1枚の写真から複数の葉が出たときは、それぞれを判定して平均（mean）と最大（max）を出す。
    葉が見つからなかった写真は、写真全体をそのまま使う。
    （fg_mask / fg_box は以前の ML Kit 版の名残。MediaPipe 版の crop では作らない）

比べる方法（PlantDoc のピーマンの写真 132枚、写真単位の3分割の交差検証。
            分割は tools/train_pepper_disease_detector.py と同じなので、--dis_rows で結果を組み合わせられる）:
    A              画像全体 → 元の分類モデル（今のアプリ）
    S0_<切り抜き>  切り抜き → 元の分類モデル（切り抜きだけの効果）
    S1_<切り抜き>  切り抜き → 切り抜いた画像で学習し直した分類モデル
    E_<切り抜き>   S1 と 2クラス検出モデル（C2）の平均（--dis_rows を付けたときだけ）
    S0f / S1f      S0 / S1 で、左右反転した葉も判定して平均したもの（テスト時の拡張。学習は同じ）
    しきい値 0.2〜0.5 ごとに、正答率・見逃し・誤検出を出す。

葉ごとの学習ラベル（--leaf_labels、2026-12-03 から既定は box）:
    PlantDoc は葉ごとに「病気 / 健康」の正解の枠がある。切り抜いた葉をその枠と IoU で照らし合わせ、
    葉ごとのラベルで学習する。以前（photo）は「病気の写真から切り抜いた葉は全部病気」として学習していたため、
    病気の写真に写った健康な葉も病気として覚えていた。評価は今までどおり写真単位（写真のラベル）で行う。

使い方（WSL の GPU 環境。tools/train_pepper_disease_detector.py と同じ環境でよい）:
    # 0. Interactive Segmenter のモデル（約6MB、Apache 2.0）
    curl -Lo magic_touch.tflite https://storage.googleapis.com/mediapipe-models/interactive_segmenter/magic_touch/float32/1/magic_touch.tflite

    # 1. 切り抜く写真を集める（PlantDoc のピーマン 132枚 + PlantVillage 各クラス --n_pv 枚 + 農園の写真）
    python tools/train_pepper_seg_classifier.py prepare --holdout leaf_out/voc/pepper_holdout \\
        --pv pv/raw/color --n_pv 1000 --farm_healthy "/mnt/c/Users/.../農園の健康な写真" --seg_in seg_in

    # 2. 切り抜く（CPU で 1回 0.15 秒ほど。2,000枚・葉5枚ずつで 30分ほど）
    python tools/train_pepper_seg_classifier.py crop --holdout leaf_out/voc/pepper_holdout --seg_in seg_in \\
        --seg_out seg_out --leaf_detector leaf_out/model/leaf_detector.tflite --segmenter magic_touch.tflite

    # 3. 学習と比較（GPU）
    python tools/train_pepper_seg_classifier.py train --seg_in seg_in --seg_out seg_out \\
        --holdout leaf_out/voc/pepper_holdout --base_model "/mnt/c/Users/.../pepper_model.h5" \\
        --dis_rows dis_out/eval_rows.json --out seg_cls_out --final

    出力: seg_cls_out/results.txt（比較の表）、seg_cls_out/eval_rows.json（写真ごとのスコア）
          --final を付けると、PlantDoc を全部使った最終モデル seg_cls_out/final_<切り抜き>.tflite も作る。

注意:
    - --base_model は、PlantDoc を学習に使っていない元のピーマンのモデル（pepper_model.h5）にする。
      71c4ly1v などは評価用の写真を学習しているので、比較が良く出すぎる。
    - 農園の健康な写真（--farm_healthy）は、学習には「健康」として入れ、評価では同じ3分割で
      「何枚を誤って病気と判定したか」だけを別に出す（病気の写真がないので見逃しは測れない）。
    - 画像は 0〜255 のままモデルに渡す（モデル内部に Rescaling(1/255) があるため。アプリと同じ）。
    - スマホで作った seg_out（ML Kit 版の SegExportActivity の出力）も同じ形式なので、train にそのまま渡せる。
"""
import argparse, csv, collections, glob, json, os, random, shutil, sys, time

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from train_pepper_disease_detector import PV_CLASSES, load_plantdoc  # noqa: E402

VARIANTS = ['subject_mask', 'subject_box', 'fg_mask', 'fg_box']
S = 256  # 分類モデルの入力の大きさ


# ---------------------------------------------------------------- 1. 写真を集める

def pd_folds(holdout, folds, seed):
    """train_pepper_disease_detector.py と同じ分け方で、PlantDoc の写真を k 分割する。"""
    random.seed(seed)
    items = load_plantdoc(holdout)
    random.shuffle(items)
    out = {}
    for i in range(folds):
        for stem, ip, objs in items[i::folds]:
            y = int(any(c == 'pepper_spot' for c, _ in objs))  # 1 = 病気
            out[stem] = (i, y, ip, objs)
    return out


def cmd_prepare(args):
    shutil.rmtree(args.seg_in, ignore_errors=True)
    n = collections.Counter()
    for stem, (_, _, ip, _) in pd_folds(args.holdout, args.folds, args.seed).items():
        os.makedirs(f'{args.seg_in}/pd', exist_ok=True)
        shutil.copy(ip, f'{args.seg_in}/pd/{stem}.jpg'); n['pd'] += 1
    rnd = random.Random(args.seed)
    for c, _ in PV_CLASSES:
        fs = sorted(glob.glob(f'{args.pv}/{c}/*'))
        rnd.shuffle(fs)
        d = f'{args.seg_in}/pv/{c}'
        os.makedirs(d, exist_ok=True)
        for f in fs[:args.n_pv]:
            Image.open(f).convert('RGB').save(f'{d}/{os.path.splitext(os.path.basename(f))[0]}.jpg', quality=95)
            n[c] += 1
    if args.farm_healthy:
        d = f'{args.seg_in}/farm_healthy'
        os.makedirs(d, exist_ok=True)
        for f in sorted(glob.glob(f'{args.farm_healthy}/**/*', recursive=True)):
            if os.path.splitext(f)[1].lower() in ('.jpg', '.jpeg', '.png'):
                shutil.copy(f, f'{d}/farm{n["farm"]:04d}{os.path.splitext(f)[1].lower()}'); n['farm'] += 1
    print('集めた写真:', dict(n))
    print(f'次は adb push {args.seg_in} /sdcard/Android/data/com.example.cameraapp/files/')


# ---------------------------------------------------------------- 1b. デスクトップで切り抜く（MediaPipe）

MAX_SIDE = 1024        # 長い辺をここまで縮めてから切り抜く（アプリの LeafCropper と同じ）
DET_SCORE = 0.3        # 葉の検出のしきい値
MIN_MASK_IN_BOX = 0.2  # 枠の中で切り抜けた割合がこれ未満なら、切り抜き失敗として枠だけを使う


def leaf_crops(det, seg, img, max_leaves):
    """葉の検出モデルで葉の枠を見つけ、枠の中心を「タップ位置」として Interactive Segmenter で葉を切り抜く。

    返り値: [(枠 (x0, y0, x1, y1), 輪郭の外を黒くした画像, 枠で切り出しただけの画像, 枠の中の葉の割合), ...]
    輪郭は枠の中だけを使う（隣の葉や株全体まで選ばれても、枠の外は捨てる）。
    """
    import mediapipe as mp
    from mediapipe.tasks.python import vision
    from mediapipe.tasks.python.components.containers import keypoint as kp
    a = np.asarray(img)
    H, W = a.shape[:2]
    mi = mp.Image(image_format=mp.ImageFormat.SRGB, data=np.ascontiguousarray(a))
    ds = [d for d in det.detect(mi).detections if d.categories[0].score >= DET_SCORE]
    ds = sorted(ds, key=lambda d: -d.categories[0].score)[:max_leaves]
    out = []
    for d in ds:
        b = d.bounding_box
        x0, y0 = max(0, b.origin_x), max(0, b.origin_y)
        x1, y1 = min(W, b.origin_x + b.width), min(H, b.origin_y + b.height)
        if x1 - x0 < 16 or y1 - y0 < 16:
            continue
        roi = vision.InteractiveSegmenterRegionOfInterest(
            format=vision.InteractiveSegmenterRegionOfInterest.Format.KEYPOINT,
            keypoint=kp.NormalizedKeypoint((x0 + x1) / 2 / W, (y0 + y1) / 2 / H))
        m = seg.segment(mi, roi).category_mask.numpy_view()[y0:y1, x0:x1] == 0  # 0 = 選ばれた物
        box = a[y0:y1, x0:x1]
        frac = float(m.mean())
        masked = box.copy()
        if frac >= MIN_MASK_IN_BOX:
            masked[~m] = 0
        out.append(((x0, y0, x1, y1), Image.fromarray(masked), Image.fromarray(box), frac))
    return out


def cmd_crop(args):
    from mediapipe.tasks import python as mpt
    from mediapipe.tasks.python import vision
    det = vision.ObjectDetector.create_from_options(vision.ObjectDetectorOptions(
        base_options=mpt.BaseOptions(model_asset_path=args.leaf_detector), max_results=10, score_threshold=0.05))
    seg = vision.InteractiveSegmenter.create_from_options(vision.InteractiveSegmenterOptions(
        base_options=mpt.BaseOptions(model_asset_path=args.segmenter), output_category_mask=True,
        output_confidence_masks=False))
    files = sorted(f for f in glob.glob(f'{args.seg_in}/**/*', recursive=True)
                   if os.path.splitext(f)[1].lower() in ('.jpg', '.jpeg', '.png'))
    shutil.rmtree(args.seg_out, ignore_errors=True)
    os.makedirs(args.seg_out)
    n = collections.Counter()
    t0 = time.time()
    with open(f'{args.seg_out}/manifest.csv', 'w', newline='', encoding='utf-8') as fp:
        w = csv.writer(fp)
        w.writerow('src,kind,index,x0,y0,x1,y1,img_w,img_h,area_frac,mask_file,box_file'.split(','))
        for i, f in enumerate(files):
            rel = os.path.relpath(f, args.seg_in).replace(os.sep, '/')
            img = Image.open(f).convert('RGB')
            sc = min(1.0, MAX_SIDE / max(img.size))
            if sc < 1:
                img = img.resize((round(img.width * sc), round(img.height * sc)), Image.BILINEAR)
            crops = leaf_crops(det, seg, img, args.max_leaves)
            if not crops:
                w.writerow([rel, 'none', 0, 0, 0, 0, 0, img.width, img.height, 0, '', '']); n['葉なし'] += 1
            stem = os.path.splitext(rel)[0]
            for j, (b, masked, box, frac) in enumerate(crops):
                mf, bf = f'{stem}__subject{j}_mask.jpg', f'{stem}__subject{j}_box.jpg'
                os.makedirs(os.path.dirname(f'{args.seg_out}/{mf}'), exist_ok=True)
                masked.save(f'{args.seg_out}/{mf}', quality=95)
                box.save(f'{args.seg_out}/{bf}', quality=95)
                w.writerow([rel, 'subject', j, *b, img.width, img.height, f'{frac:.4f}', mf, bf])
                n['葉'] += 1; n['切り抜き失敗（枠だけ）'] += frac < MIN_MASK_IN_BOX
            if (i + 1) % 200 == 0:
                print(f'{i + 1} / {len(files)}（{time.time() - t0:.0f} 秒）', flush=True)
    print(f'完了: {len(files)} 枚、', dict(n))


# ---------------------------------------------------------------- 2. 切り抜きの読み込み

def load_manifest(seg_out):
    """manifest.csv を {元画像の相対パス: [行, ...]} にする。"""
    by = collections.defaultdict(list)
    with open(f'{seg_out}/manifest.csv', encoding='utf-8') as f:
        for r in csv.DictReader(f):
            by[r['src']].append(r)
    return by


def img_arr(path):
    return np.asarray(Image.open(path).convert('RGB').resize((S, S), Image.BILINEAR), np.uint8)


def crops_for(src, man, args, variant):
    """1枚の写真の切り抜き（256×256 の uint8 の配列のリスト）と、それぞれの枠（manifest の画像の座標）。
    切り抜きが見つからなければ写真全体（枠は None）。"""
    kind, style = variant.split('_')
    rows = [r for r in man.get(src, []) if r['kind'] == kind and r[f'{style}_file']]
    if kind == 'subject':
        rows = sorted(rows, key=lambda r: int(r['index']))[:args.max_subjects]
    if not rows:
        return [img_arr(f'{args.seg_in}/{src}')], [None]
    boxes = [(tuple(int(r[k]) for k in ('x0', 'y0', 'x1', 'y1')), int(r['img_w'])) for r in rows]
    return [img_arr(f'{args.seg_out}/{r[style + "_file"]}') for r in rows], boxes


def iou(a, b):
    ix = max(0, min(a[2], b[2]) - max(a[0], b[0])); iy = max(0, min(a[3], b[3]) - max(a[1], b[1]))
    inter = ix * iy
    u = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
    return inter / u if u > 0 else 0.0


def leaf_labels(boxes, y, objs, img_w, args, stats):
    """切り抜いた葉ごとの学習ラベル（1=病気、0=健康、None=学習に使わない）。

    --leaf_labels box: PlantDoc の正解の枠（葉ごとに病気/健康の印がある）と IoU で照らし合わせ、
        一番重なる枠の印を使う。重なりが --iou 未満の葉は、健康な写真なら健康、病気の写真なら学習に使わない
        （病気の写真に写った、印のない葉が病気かどうか分からないため）。
    --leaf_labels photo: 写真のラベルをそのまま全部の葉に付ける（以前のやり方）。
    """
    out = []
    for b in boxes:
        if args.leaf_labels == 'photo' or b is None:
            out.append(y); stats['写真のラベル'] += 1; continue
        (x0, y0, x1, y1), mw = b
        sc = mw / img_w  # manifest の画像は長い辺を縮めていることがある
        best, lab = 0.0, None
        for c, (gx0, gy0, gx1, gy1) in objs:
            v = iou((x0, y0, x1, y1), (gx0 * sc, gy0 * sc, gx1 * sc, gy1 * sc))
            if v > best:
                best, lab = v, int(c == 'pepper_spot')
        if best >= args.iou:
            out.append(lab)
            stats['枠と照合: 病気' if lab else '枠と照合: 健康'] += 1
            if y == 1 and lab == 0:
                stats['病気の写真の健康な葉（以前は病気として学習）'] += 1
        elif y == 0:
            out.append(0); stats['照合できず: 健康な写真なので健康'] += 1
        else:
            out.append(None); stats['照合できず: 病気の写真なので学習に使わない'] += 1
    return out


def collect(args, man, variant, folds_pd):
    """写真ごとの (グループ, 分割, ラベル(1=病気), 切り抜きのリスト, 写真全体) を作る。"""
    photos = []
    stats = collections.Counter()
    for stem, (k, y, ip, objs) in folds_pd.items():
        src = f'pd/{stem}.jpg'
        crops, boxes = crops_for(src, man, args, variant)
        img_w = Image.open(f'{args.seg_in}/{src}').width
        photos.append(dict(group='pd', name=stem, fold=k, y=y, crops=crops,
                           labels=leaf_labels(boxes, y, objs, img_w, args, stats),
                           whole=img_arr(f'{args.seg_in}/{src}')))
    for c, _ in PV_CLASSES:
        y = int('Bacterial_spot' in c)
        for f in sorted(glob.glob(f'{args.seg_in}/pv/{c}/*')):
            src = f'pv/{c}/{os.path.basename(f)}'
            crops, _ = crops_for(src, man, args, variant)
            photos.append(dict(group='pv', name=src, fold=-1, y=y, crops=crops, labels=[y] * len(crops), whole=None))
    farm = sorted(glob.glob(f'{args.seg_in}/farm_healthy/*'))
    for i, f in enumerate(farm):
        src = f'farm_healthy/{os.path.basename(f)}'
        crops, _ = crops_for(src, man, args, variant)
        photos.append(dict(group='farm', name=src, fold=i % args.folds, y=0, crops=crops, labels=[0] * len(crops),
                           whole=img_arr(f)))
    print(f'  PlantDoc の葉のラベル（{args.leaf_labels}）:', dict(stats), flush=True)
    return photos


# ---------------------------------------------------------------- 3. 学習

def train_model(tf, args, photos, hold_fold):
    """hold_fold 以外の写真の切り抜きで、元のモデルから学習し直す。hold_fold=None なら全部使う。"""
    from train_wandb import make_augmenter, set_stage, split_model
    xs, ys = [], []
    for p in photos:
        if hold_fold is not None and p['fold'] == hold_fold:
            continue
        rep = args.pd_repeat if p['group'] in ('pd', 'farm') else 1
        for _ in range(rep):
            for c, lab in zip(p['crops'], p['labels']):
                if lab is None:
                    continue
                xs.append(c); ys.append(0 if lab == 1 else 1)  # 出力0 = Bacterial spot、1 = healthy
    x = np.stack(xs); y = np.array(ys, np.int32)
    print(f'  学習データ {len(y)} 枚（病気 {(y == 0).sum()} / 健康 {(y == 1).sum()}）', flush=True)
    aug = make_augmenter(tf, args.augment, args.seed)
    ds = tf.data.Dataset.from_tensor_slices((x, y)).shuffle(len(y), seed=args.seed).batch(args.batch_size)
    ds = ds.map(lambda a, b: (tf.cast(a, tf.float32), b), num_parallel_calls=tf.data.AUTOTUNE)
    if aug is not None:
        ds = ds.map(lambda a, b: (aug(a, training=True), b), num_parallel_calls=tf.data.AUTOTUNE)
    ds = ds.prefetch(tf.data.AUTOTUNE)
    model = tf.keras.models.load_model(args.base_model, compile=False)
    _, backbone, head = split_model(tf, model)
    for epochs, lr, layers in ((args.epochs_head, args.lr_head, 0), (args.epochs_finetune, args.lr_finetune, args.finetune_layers)):
        if epochs <= 0:
            continue
        set_stage(tf, model, backbone, head, layers)
        model.compile(optimizer=tf.keras.optimizers.Adam(lr), loss='sparse_categorical_crossentropy', metrics=['accuracy'])
        model.fit(ds, epochs=epochs, verbose=2)
    return model


def p_dis(model, arrs, flip=False):
    """病気（出力0）の確率。flip=True なら左右反転した画像の確率との平均（テスト時の拡張）。"""
    x = np.stack(arrs).astype(np.float32)
    p = model.predict(x, batch_size=32, verbose=0)[:, 0]
    if flip:
        p = (p + model.predict(x[:, :, ::-1], batch_size=32, verbose=0)[:, 0]) / 2
    return p


# ---------------------------------------------------------------- 4. 評価

def table(rows, keys, names, group, thresholds=(0.2, 0.3, 0.4, 0.5)):
    rs = [r for r in rows if r['group'] == group]
    if not rs:
        return []
    y = np.array([r['y'] for r in rs])
    lines = []
    if group == 'pd':
        lines.append(f'PlantDoc のピーマンの写真 {len(y)} 枚（病気 {y.sum()} / 健康 {(1 - y).sum()}）、{len(set(r["fold"] for r in rs))} 分割の交差検証')
    else:
        lines.append(f'農園の健康な写真 {len(y)} 枚（誤って病気と判定した枚数だけ）')
    for key in keys:
        if key not in rs[0]:
            continue
        s = np.array([r[key] for r in rs])
        lines.append(names.get(key, key))
        for t in thresholds:
            p = s >= t
            if group == 'pd':
                lines.append(f'   しきい値 {t}: 正答率 {(p == y).mean():.1%}  見逃し {int(((~p) & (y == 1)).sum())}/{y.sum()}'
                             f'  誤検出 {int((p & (y == 0)).sum())}/{(1 - y).sum()}')
            else:
                lines.append(f'   しきい値 {t}: 誤検出 {int(p.sum())}/{len(y)}')
    return lines


def cmd_train(args):
    import tensorflow as tf
    tf.keras.utils.set_random_seed(args.seed)
    man = load_manifest(args.seg_out)
    folds_pd = pd_folds(args.holdout, args.folds, args.seed)
    variants = [v.strip() for v in args.variants.split(',') if v.strip()]
    for v in variants:
        if v not in VARIANTS:
            sys.exit(f'--variants は {VARIANTS} から選ぶ: {v}')
    n_none = sum(1 for rs in man.values() if all(r['kind'] == 'none' for r in rs))
    print(f'切り抜きの一覧: {len(man)} 枚（被写体なし {n_none} 枚）')
    os.makedirs(args.out, exist_ok=True)

    dis = {}
    if args.dis_rows:
        for r in json.load(open(args.dis_rows)):
            dis[os.path.splitext(r['file'])[0]] = r
    base = tf.keras.models.load_model(args.base_model, compile=False)
    rows = {}  # (group, name) -> 行
    t0 = time.time()
    for v in variants:
        print(f'\n===== 切り抜き方: {v} =====', flush=True)
        photos = collect(args, man, v, folds_pd)
        evals = [p for p in photos if p['group'] in ('pd', 'farm')]
        for p in evals:
            r = rows.setdefault((p['group'], p['name']), dict(group=p['group'], file=p['name'], fold=p['fold'], y=p['y']))
            if 'A' not in r:
                r['A'] = float(p_dis(base, [p['whole']])[0])
            s = p_dis(base, p['crops'])
            r[f'S0_{v}'] = float(s.mean()); r[f'S0max_{v}'] = float(s.max())
            r[f'S0f_{v}'] = float(p_dis(base, p['crops'], flip=True).mean())
            r[f'n_{v}'] = len(p['crops'])
        for k in range(args.folds):
            print(f'-- 分割 {k} を評価に使う（{(time.time() - t0) / 60:.0f} 分経過）', flush=True)
            m = train_model(tf, args, photos, k)
            for p in evals:
                if p['fold'] != k:
                    continue
                s = p_dis(m, p['crops'])
                r = rows[(p['group'], p['name'])]
                r[f'S1_{v}'] = float(s.mean()); r[f'S1max_{v}'] = float(s.max())
                r[f'S1f_{v}'] = float(p_dis(m, p['crops'], flip=True).mean())
                d = dis.get(p['name'])
                if d is not None and p['group'] == 'pd':
                    r[f'E_{v}'] = (r[f'S1_{v}'] + d['C2']) / 2
                    r['C2'] = d['C2']
            del m
            tf.keras.backend.clear_session()
        with open(f'{args.out}/eval_rows.json', 'w') as f:
            json.dump(list(rows.values()), f, indent=1)
        if args.final:
            print(f'-- 最終モデル（PlantDoc を全部使う）', flush=True)
            m = train_model(tf, args, photos, None)
            m.save(f'{args.out}/final_{v}.h5')
            from train_wandb import export_tflite
            export_tflite(tf, m, f'{args.out}/final_{v}.tflite')
            print(f'   書き出し: {args.out}/final_{v}.tflite')
            del m
            tf.keras.backend.clear_session()

    names = {'A': 'A 画像全体 → 元の分類モデル（今のアプリ）', 'C2': 'C2 病気/健康の検出モデル（参考）'}
    keys = ['A', 'C2']
    for v in variants:
        names.update({f'S0f_{v}': f'S0 {v} → 元の分類モデル（平均、左右反転も判定して平均）',
                      f'S1f_{v}': f'S1 {v} → 学習し直した分類モデル（平均、左右反転も判定して平均）',
                      f'S0_{v}': f'S0 {v} → 元の分類モデル（平均）', f'S0max_{v}': f'S0 {v} → 元の分類モデル（最大）',
                      f'S1_{v}': f'S1 {v} → 学習し直した分類モデル（平均）', f'S1max_{v}': f'S1 {v} → 学習し直した分類モデル（最大）',
                      f'E_{v}': f'E {v}: S1（平均）と C2 の平均'})
        keys += [f'S0_{v}', f'S0f_{v}', f'S0max_{v}', f'S1_{v}', f'S1f_{v}', f'S1max_{v}', f'E_{v}']
    rs = list(rows.values())
    lines = table(rs, keys, names, 'pd')
    farm = table(rs, keys, names, 'farm')
    if farm:
        lines += [''] + farm
    lines += ['', f'学習時間: {(time.time() - t0) / 60:.0f} 分。設定: ' + json.dumps(
        {k: getattr(args, k) for k in ('variants', 'leaf_labels', 'iou', 'epochs_head', 'epochs_finetune', 'finetune_layers', 'lr_head',
                                       'lr_finetune', 'augment', 'pd_repeat', 'max_subjects', 'batch_size', 'seed')}, ensure_ascii=False)]
    text = '\n'.join(lines)
    print('\n' + text)
    with open(f'{args.out}/results.txt', 'w') as f:
        f.write(text + '\n')


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest='cmd', required=True)
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument('--holdout', required=True, help='train_leaf_detector.py が作った pepper_holdout')
    common.add_argument('--seg_in', default='seg_in', help='スマホに送る写真のフォルダ')
    common.add_argument('--folds', type=int, default=3)
    common.add_argument('--seed', type=int, default=0, help='分割の乱数。train_pepper_disease_detector.py と同じ 0 にする')

    p = sub.add_parser('prepare', parents=[common], help='切り抜く写真を集める')
    p.add_argument('--pv', required=True, help='PlantVillage の raw/color フォルダ')
    p.add_argument('--n_pv', type=int, default=1000, help='PlantVillage から各クラス何枚使うか')
    p.add_argument('--farm_healthy', default=None, help='農園で撮った健康なピーマンの写真のフォルダ（任意）')

    c = sub.add_parser('crop', parents=[common], help='デスクトップで葉を切り抜く（MediaPipe）')
    c.add_argument('--seg_out', default='seg_out', help='切り抜いた画像と manifest.csv の出力先')
    c.add_argument('--leaf_detector', required=True, help='葉の検出モデル（leaf_detector.tflite）')
    c.add_argument('--segmenter', required=True, help='Interactive Segmenter のモデル（magic_touch.tflite）')
    c.add_argument('--max_leaves', type=int, default=5, help='1枚の写真から切り抜く葉の数（検出スコアの高い順）')

    t = sub.add_parser('train', parents=[common], help='切り抜いた画像で学習し直して比べる')
    t.add_argument('--seg_out', required=True, help='スマホから adb pull した seg_out')
    t.add_argument('--base_model', required=True, help='元のピーマンの分類モデル（.h5。PlantDoc で学習していないもの）')
    t.add_argument('--out', default='seg_cls_out')
    t.add_argument('--variants', default='subject_mask,subject_box', help=f'切り抜き方（カンマ区切り）: {",".join(VARIANTS)}')
    t.add_argument('--dis_rows', default=None, help='train_pepper_disease_detector.py の eval_rows.json（C2 と組み合わせる）')
    t.add_argument('--leaf_labels', choices=['box', 'photo'], default='box',
                   help='PlantDoc の葉の学習ラベル。box: 正解の枠と照らし合わせて葉ごとに付ける、photo: 写真のラベルを全部の葉に付ける')
    t.add_argument('--iou', type=float, default=0.3, help='--leaf_labels box で正解の枠と照合したとみなす IoU')
    t.add_argument('--max_subjects', type=int, default=5, help='1枚の写真から使う被写体の数（面積の大きい順）')
    t.add_argument('--pd_repeat', type=int, default=3, help='PlantDoc と農園の写真を学習に何回入れるか')
    t.add_argument('--epochs_head', type=int, default=5)
    t.add_argument('--epochs_finetune', type=int, default=10)
    t.add_argument('--lr_head', type=float, default=1e-3)
    t.add_argument('--lr_finetune', type=float, default=1e-5)
    t.add_argument('--finetune_layers', type=int, default=30)
    t.add_argument('--augment', choices=['none', 'light', 'strong'], default='light')
    t.add_argument('--batch_size', type=int, default=16)
    t.add_argument('--final', action='store_true', help='PlantDoc を全部使った最終モデル（tflite）も作る')
    args = ap.parse_args()
    {'prepare': cmd_prepare, 'crop': cmd_crop, 'train': cmd_train}[args.cmd](args)


if __name__ == '__main__':
    main()
