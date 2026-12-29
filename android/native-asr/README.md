# Echo Show 5 第2世代向けの端末内音声認識

対象は LineageOS 18.1 の cronos です。32 bit Android、ARMv8 AArch32 の Cortex-A53 を前提にしています。専用ビルドでは ABI が armeabi-v7a に限られます。別機種に配布する場合は通常ビルドを使ってください。

## ビルド

通常の Android ビルド環境に加え、Linux x86_64、Rust 1.95.0、Android NDK r28b と Git が必要です。リポジトリのルートで実行します。

```sh
export ANDROID_NDK_HOME=/path/to/android-ndk-r28b
export RUSTUP_TOOLCHAIN=1.95.0
rustup target add armv7-linux-androideabi
python3 build.py
cd android
KOHAKU_ARMV7_ASR=1 bash build-apk.sh
```

`KOHAKU_ARMV7_ASR` を省略すると従来の WebAssembly 版を作成します。初回は [chibi-runtime v0.6.0](https://github.com/simulacra-inc/chibi-runtime/tree/577cf2ba0f7dc8dbd65331bac760f380dc37bb2e) の指定コミットと Cargo.lock に記載の依存関係を取得します。取得済みの Git 作業ツリーは `CHIBI_SRC` で指定できます。ビルド先 `KOHAKU_ASR_BUILD` の既定は本ディレクトリの .build です。どちらも指定する場合は絶対パスを使います。

## 動作

- 単体モードで画面が前面にある場合だけ、従来と同じ 16 kHz モノラルの 16 bit PCM を受け取ります。マイクからの録音時間や発話終了判定は変更していません。モデルを APK から直接読み、処理後に解放します。音声や認識内容はログに出しません。
- chibi-asr int4 の重み、余白、トークン、ビーム幅、候補の再採点、出力選択は従来と同じです。上流の Rust 実装に、行列の列方向の分割、ARM NEON による演算、正規化と活性化関数の処理を加えました。呼び出し元と補助スレッド最大3本で計算します。計算順序を保つため fast-math を使わず、積和の融合を無効にしています。プラットフォーム間で全浮動小数点演算のビット単位の一致は保証しません。
- JNI が利用できない場合は元の Worker に同じ音声を渡します。聞き取りが空のときには再試行しません。中止・画面切替後の認識結果を破棄します。ネイティブ処理自体はその発話の終了まで継続します。
- 認識の計算中だけ Live2D の描画上限を毎秒6フレームに下げます。音声の入力や発話終了の判定には影響しません。結果の受け取り時と中止時に描画上限を元に戻します。
- `bash native-asr/build.sh bench` は APK 用ライブラリの代わりにテスト用実行ファイルを作ります。引数は同じ int4 GGUF と、16 kHz モノラルの符号付き 16 bit リトルエンディアン PCM ファイル群です。テスト版は文字列も表示するため、公開可能なサンプル専用です。

## 検証

```sh
# リポジトリのルートで実行
node --test android/standalone.test.mjs android/chibi/worker.test.mjs
node hub.test.js
node wake.test.js
```

実機上の「•••」→「常駐設定」→「合成音声で認識テスト」で、端末内で作った「今何時？」を認識します。時間は認識の呼び出しから結果の受け取りまでです。音声合成や発話終了待ちの時間は含みません。Android ログの `Kohaku local: native asr` は JNI、`Kohaku local: asr` は従来の Worker です。
