# 第三者の著作物

- Echo Show 5 専用ビルドは chibi-runtime 0.6.0 の chibi-core と chibi-asr に ARM NEON 演算と並列処理を加えています。[変更内容](android/native-asr/README.md) と APK の assets/chibi/native-notices.txt を参照してください。
- Muse 対応版は [muse-gadget-android v0.4.0](https://github.com/nuitsjp/muse-gadget-android/releases/tag/v0.4.0) の core と media-rtc を使用します。Android 向けのコミュニティ実装です。[依存関係](android/muse/deps.lock) と APK 内の assets/muse-gadget-android/ のライセンスと通知を参照してください。

- Android 単体モードでは [chibi-runtime 0.6.0](https://github.com/simulacra-inc/chibi-runtime) と chibi-tts、chibi-yomi、chibi-asr の int4 モデルおよび辞書を同梱します。[取得元とビルド方法](android/chibi/README.md) を参照してください。配布物の識別情報とライセンスは APK の assets/chibi/NOTICE.txt、assets/chibi/LICENSE.txt で確認できます。

- Live2D Cubism Core は各自で公式 SDK から取得します。利用やアプリの再配布には [Live2D のライセンス](https://www.live2d.com/eula/live2d-proprietary-software-license-agreement_en.html) を確認してください。
- [Arch-chan](https://github.com/Speykious/arch-chan/tree/ed43dcf7e88d56f79d2e42fecb084bf6923f44e0) のランタイムデータは CC0 1.0 です。モデルのファイル群は web/model.json に格納し、使用条件は [画面内のクレジット](web/credits.json) に収録しています。
- PixiJS 6.5.10 と pixi-live2d-display 0.4.0 は MIT ライセンスです。[PixiJS](web/PIXI-LICENSE.txt) と [pixi-live2d-display](web/DISPLAY-LICENSE.txt) のライセンスを参照してください。
- port/ と linux/ の音声エンジンは [irodori-cpu v0.1.4](https://github.com/nyosegawa/irodori-cpu) を改変しています。[Apache 2.0](licenses/irodori-cpu-LICENSE.txt) が適用されます。Windows 移植、分割デコード、進捗通知、CPU 別の最適化などの変更点を [Windows](engine.py) と [Linux](linux/bundle.py) の NOTICE 生成処理に記載しています。
- 音声モデルは [Irodori-TTS-v5-Small-MF-GGUF](https://huggingface.co/sakasegawa/Irodori-TTS-v5-Small-MF-GGUF) から実行時に取得します。[モデルカードと利用上の制限](voices/README.md)、[MIT](voices/LICENSE-MIT)、[Apache 2.0](voices/LICENSE-APACHE-2.0) を参照してください。音声クリップは合成音声です。
- 雑音除去には [RNNoise](rnnoise-LICENSE.txt)、[shiguredo rnnoise-wasm](shiguredo-LICENSE.txt)、[@sapphi-red/web-noise-suppressor](package/LICENSE) を使用しています。ビルド時にワークレットの準備完了通知を追加します。
- QR コードには [jsQR](android/assets/jsQR-LICENSE.txt)、[qrcode-generator](android/qr/package/qrcode.js) および [go-qrcode](vendor/github.com/skip2/go-qrcode/LICENSE) を使用しています。
- スマホ設定の送信には [@noble/ciphers 2.5.0](https://github.com/paulmillr/noble-ciphers) の AES-GCM を使用しています。[MIT ライセンス](android/qr/noble-ciphers-LICENSE.txt) を設定ページに同梱しています。
- ビルド済みアプリの関連ライセンスとして [Go](licenses/Go-LICENSE.txt) と [MinGW](licenses/MinGW-Copyright.txt) を収録しています。
- 呼びかけ判定モデルの作成には Irodori-TTS v5 Small MF と HTS Voice “Mei” による合成音声を使用しました。HTS Voice “Mei” は MMDAgent Project Team による作品です。Copyright (c) 2009–2013 Nagoya Institute of Technology, Department of Computer Science. CC BY 3.0 https://creativecommons.org/licenses/by/3.0/ ・ http://www.mmdagent.jp/ 。元の HTS 音声モデルは同梱していません。
- 時計の [Outfit](web/fonts/outfit-OFL.txt) と日本語の [Zen Maru Gothic](web/fonts/zenmarugothic-OFL.txt) は Google Fonts から取得し、使用文字を絞った WOFF2 として同梱しています。いずれも SIL Open Font License 1.1 です。
- 天気予報と地域検索は [Open-Meteo](https://open-meteo.com/) を利用します。地域検索データは [GeoNames](https://www.geonames.org/) によるものです。
- 近接判定に [pico の facefinder v6](https://github.com/nenadmarkus/pico/blob/6ed0feb156a66965b0383fa0e1f5cf2573239567/core/facefinder) を使用しています。検出モデルは [web/facefinder](web/facefinder) にそのまま収録し、[モデルの仕様](https://github.com/nenadmarkus/pico/blob/6ed0feb156a66965b0383fa0e1f5cf2573239567/core/picornt.c) に基づいて JavaScript で判定します。[MIT ライセンス](licenses/pico-LICENSE.txt) が適用されます。
