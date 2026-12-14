# こはく Link

Live2D キャラクターの「こはく」と日本語で話せる、部屋に置くための常駐型 AI アシスタントです。バージョン 1.12 では、前日の出来事を手帳に残し、後日こはくから話の続きを聞けます。

![「明日、面接なんだ」と伝えた翌日にこはくが質問する画面。テストデータでの表示例](docs/follow-up.png)

## 動作構成

| 対象 | 主な機能 |
| --- | --- |
| Windows x64 | ブラウザーで動く画面とローカルサーバー。単体利用、Android の接続先の両方に対応 |
| Android 8 以上 | 縦横対応の軽量画面。Windows または Linux に音声合成を依頼 |
| Linux x86_64 | GPU 不要の Irodori 音声合成、会話 API、手帳の暗号化データの保存。LAN と HTTPS 経由の WAN に対応 |

常駐モードで呼びかけを待ち、長い会話にはリアルタイム通話を使えます。こはくが話すときは、声に合わせて口や表情を動かします。予定、タイマー、メモなどの定型操作には端末内で処理できるものがあります。

## 使い方

1. Windows でビルドした EXE を起動します。Android では接続先サーバーを用意してから APK をインストールし、ペアリングします。
2. 常駐画面でこはくの名前の横にある気分表示を押し、「声かけを試す」を選びます。API キーは不要です。音声の利用には Irodori モデルの準備が必要です。
3. 手帳の「距離感」で自動記録と声かけの頻度を設定します。「明日、面接なんだ」と入力し、手帳で次に聞く質問と日時を確認できます。
4. 音声認識、自由会話、写真の相談、ウェブ検索を使う場合は OpenAI API キーを設定してください。API の利用料がかかります。

[操作ガイド](update-guide.txt) · [Windows と Android の接続](link-guide.txt) · [Linux サーバー](linux/README.txt) · [WAN の設定](linux/WAN.txt) · [OpenAPI](linux/openapi.yaml)

## ソースからビルド

Linux x86_64 上の Bash を使います。Go 1.27.5、Python 3（python コマンド）、Node.js 24、C++17 対応の GCC、file コマンドで検証しています。音声エンジンの実行には AVX2、FMA、F16C に対応した CPU が必要です。

### Linux サーバー単体

静的リンクに必要な標準ライブラリを含む g++ を用意してください。リポジトリのルートで実行します。

```sh
bash linux/build.sh
./linux/dist/kohaku-server --help
```

[起動ガイド](linux/README.txt) に従って起動します。音声モデルは初回に約 1.65 GB ダウンロードします。既存のモデルは --model で指定できます。

### Windows、Android、Linux の一括ビルド

- [Cubism SDK for Web](https://www.live2d.com/sdk/download/web/) の利用条件を確認し、Core の live2dcubismcore.min.js を **web/live2dcubismcore.min.js** に配置します。Core はこのリポジトリの管理対象外です。
- Windows 用に MinGW-w64 の x86_64-w64-mingw32-g++-posix を PATH に追加します。
- Android 用に JDK 21、OpenSSL、Android SDK Platform 35 と Build Tools 35.0.0 を用意し、ANDROID_HOME を指定します。別の配置では ANDROID_PLATFORM と ANDROID_BUILD_TOOLS に各ディレクトリを設定できます。

```sh
./release.sh
```

成果物は dist/ に生成されます。初回は独自の Android 署名鍵を生成します。更新に必要な android/release.jks と android/.sign は非公開で保管してください。署名が異なる APK への上書き更新はできません。

### テスト

```sh
for test in *.test.js gatecheck.js; do node "$test" || exit 1; done
```

一括ビルドでは Go のテスト、APK の署名検証、アーカイブ内容の確認も行います。[開発メモ](DEVELOPMENT.md) に実装の詳細があります。

## プライバシーと制約

- 初回はカメラとマイクの利用許可を求めます。「お部屋の設定」で個別に停止できます。待機時の動き・呼びかけの検出は端末内で行います。誤検出の可能性があります。
- 音声認識や通話中は音声が OpenAI に送られます。写真はプレビューで送信を選んだときに送ります。ウェブ検索は確認後に実行します。
- 手帳の自動記録と声かけは初期状態でオフです。オンにすると AI 会話に関連する記録が含まれます。端末内の手帳は平文、手動同期時は AES-GCM で暗号化します。声かけでは本人の識別を行いません。
- 常駐機能にはアプリの前面表示が必要です。Android は WebGL と AudioWorklet に対応した WebView が必要です。改造 Echo Show 5 実機での動作は未確認です。

## 使用素材と権利

キャラクターは RavioliMavioli 氏の [Arch-chan](https://github.com/Speykious/arch-chan/tree/ed43dcf7e88d56f79d2e42fecb084bf6923f44e0)（CC0 1.0）です。音声には Irodori-TTS v5 Small MF を使用しています。Live2D 社の公式アプリではありません。

[第三者のライセンスと変更点](THIRD_PARTY.md) を参照してください。独自部分に対する包括的なオープンソースライセンスは設定していません。
