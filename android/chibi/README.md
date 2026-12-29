# Androidの端末内音声処理

WebViewのモジュールWorkerで、読み上げと短い指示の認識を行います。WebAssembly SIMD対応のWebViewが必要です。起動時の `warm` で読みと合成のモデルを用意し、音声認識のモデルは最初に指示を受けたときに読み込みます。

## ビルド

`android/build-apk.sh` が `chibi/prepare.py` を実行します。初回はnpmとHugging Faceからバージョンを固定した配布物を取得します。実行時に使うファイルをAPKに同梱するため、端末で追加ダウンロードは発生しません。

リポジトリのルートから次のコマンドで準備とテストを個別に実行できます。テストにはNode.js 24を使います。

```sh
python3 android/chibi/prepare.py
python3 android/chibi/prepare.py --offline
node --test android/chibi/worker.test.mjs android/standalone.test.mjs
```

キャッシュは既定で `android/chibi/.cache/` に保存します。別のPCでオフラインビルドするには、このフォルダーの `runtime.tgz` と `models/` をそのままコピーし、必要に応じて環境変数 `CHIBI_CACHE` に両方を含むディレクトリの絶対パスを設定します。毎回ファイルサイズとSHA-256を照合します。検証エラーが出た場合は、表示されたキャッシュファイルを退避し、ネットワークに接続した環境で再取得してください。

## 実行時

Workerの入口は同一オリジンの `/chibi/worker.mjs` です。 `tts` は最大160文字で、音声は `mio` または `yamato`。出力は24 kHzモノラルのFloat32Arrayです。 `asr` は16 kHzモノラルのInt16Arrayを最大20秒まで受け取ります。待ち行列の処理は直列です。進行中の合成・認識を直ちに中止する場合はWorkerを終了してください。Workerにマイク権限は不要です。

## 配布物

[chibi-runtime 0.6.0](https://github.com/simulacra-inc/chibi-runtime) のカタログでリビジョンと検証値を固定しています。int4の [chibi-tts](https://huggingface.co/simulacra-inc/chibi-tts)、[chibi-yomiと辞書](https://huggingface.co/simulacra-inc/chibi-yomi)、[chibi-asr](https://huggingface.co/simulacra-inc/chibi-asr) は合計28,050,870バイトです。配布元とApache License 2.0の全文はAPK内の `assets/chibi/NOTICE.txt` と `assets/chibi/LICENSE.txt` に収録されます。
