# こはく Link の同時開発

共通の変更は Windows 単体版と Android 軽量版の両方に適用し、Linux サーバーと同じリリースで検証する。作業ディレクトリはリポジトリのルート。

## Linux サーバーの動作条件

Linux サーバーは GPU が使えず、画面もない環境で運用する。起動、Irodori 音声合成、WAN API の全機能は CPU だけで動作すること。GPU ドライバーや GPU 用ランタイムに依存させない。

音声の高速化では「高速（2ステップ）」の音質を維持し、AVX2・FMA・F16C 対応 CPU を基準にする。AVX-512 などは対応機でのみ利用する。配布前に GPU のない環境で展開したバイナリに対し、次の確認を行う。

```sh
KOH_TEST_AVX2=1 ./kohaku-server --offline --check --threads 4 --model /path/to/v5-MF.gguf
```

## 共通実装

- 常駐画面は hub.html、hub.js、voice-home.js、voice-home.css を使用する。呼びかけ練習は内蔵音声だけで動作し、外部へ送らない。接続テストは明示操作でのみ実行する。/transcribe には内蔵音声、/ask には固定文を渡し、会話履歴、手帳、カメラやマイクの入力は使わない。
- proximity.js は夜間だけ既存のカメラ追従処理から動きのある領域を受け取る。長辺160ピクセルに縮小した濃淡画像を Web Worker で処理し、近くの顔が同じ領域で2回検出されると15秒間減光を解除する。判定中は次のフレームを送らない。非表示、カメラ停止、静音時間終了時に Worker とタイマーを破棄する。node proximity.test.js で判定を検証できる。
- 夜間の減光は web/room.html の #dimmer で制御する。確認時は 23 時〜翌 7 時に画面を操作せず 7 秒待ち、減光後に「ねぇ、こはく」と呼ぶ。練習の返事、聞き取り、6 秒以上の応答待ち、読み上げ、字幕が消えた後の続きの受付中も減光せず、待機に戻ると減光することを確認する。
- 通話・発話分割・音声の再生・字幕は talk.js、設定画面は talk.html と talk.css、音声入力は mic.js と wake.js。字幕の初期値は ready。発話を中断したら字幕と再生待ちの列も破棄する。
- build.py と addon.py が画面を組み立て、host.py が Windows 専用の共有画面を追加する直前に android/base.html を生成する。生成した HTML や talk.gz は直接編集しない。
- Android 専用の描画負荷低減と UI の差分は android/mobile.py、mobile.js、mobile.css と android/src。縦横の切替時は WebView と通話を維持する。署名用の release.jks と .sign は配布物に入れず、更新時も同じものを使う。
- スマホ設定は android/phone.py がアプリ配信用とオフライン用の HTML を生成する。設定は本体の確認前に適用しない。テストは android/phone.test.mjs および android/tests/PhoneSetupServerTest.java と EchoApiTest.java にある。
- Muse は Android の追加ビルド。環境変数 KOHAKU_MUSE=1 で有効にする。android/muse/MuseLink.kt がペアリングとチャット、MuseCall.kt が通話、KohakuSkills.kt がコマンドの登録と権限判定を担当する。android/muse/policy.js は端末の値を検証し、room.js はこはくの読み上げと画面を接続する。送信結果が不確かな依頼の再送や別の AI への転送は行わない。
- Muse 対応版のビルド後は node --test android/muse.test.mjs android/phone.test.mjs を実行する。android/tests/MuseSkillsTest.java は JDK 17 と org.json、android/muse/.build 内の kohaku-muse.jar と依存 jar で実行できる。接続試験は本人の端末で行い、SDK トークン、QR の内容、音声や写真をログやソースに残さない。
- android/qr/phone-gcm.js はブラウザー向けの配布用ファイル。再生成する場合は作業用ディレクトリに `npm install --ignore-scripts @noble/ciphers@2.5.0 esbuild@0.28.2` を実行し、`import {gcm} from "@noble/ciphers/aes.js"; window.kohakuEncrypt = (key,iv,plain) => gcm(key,iv).encrypt(plain)` を encrypt.js に保存。`node_modules/.bin/esbuild encrypt.js --bundle --format=iife --target=es2020 --minify --outfile=phone-gcm.js` で生成し、同パッケージの LICENSE と一緒に android/qr/ に配置する。通常の APK ビルドに npm は不要。
- 合成処理の管理は iro.go、LAN 共有は link.go、通話接続は connect.go。Windows は service.go と vault.go を使用する。Linux は headless.go を使い、デスクトップの画面やキー保管機能を含めない。
- CPU エンジンは port/src と port/tools の実装を使う。Linux は linux/native.sh で POSIX 用 linux/gguf.cpp とビルドし、linux/bundle.py で voices/ の音声とライセンスを同梱する。Windows は port/build-worker.sh で差分ビルドした後、engine.py が engine.zip を更新する。両方のビルドを release.sh から実行する。

## リリース

作業環境で ./release.sh を実行する。共通の字幕・発話分割・マイク入力のテスト、Windows のビルド、Go のテスト、Android のビルドと署名検証、Linux のビルド、配布用ガイド・アーカイブの生成と検査を順に行う。失敗時は途中の成果物を配布しない。共通画面を変更したら Android 単独ビルドではなくこの手順で更新する。

配布前に両アプリで通話開始・割り込み・字幕の3設定と、Android の縦横回転・設定画面を確認する。Linux は --offline --model と --check で合成を確認し、接続時は音声専用モードで通話登録が拒否されることと、通話許可時の接続も確認する。鍵・ペアリング情報・ログは配布しない。

## WAN (1.2)

Linux 専用 wan.go が 127.0.0.1:18760 で HTTPS 終端プロキシから /v1 の要求を受ける。LAN の認証とは別に実装し、認証後の許可済み操作だけを link.go の dispatchLink に渡す。URL やルートを変更したら android/src/LinkClient.java、linux/openapi.yaml、linux/WAN.txt を同時に更新する。接続画面の編集元は android/assets/pair.html。WAN の接続情報は WanVault.java が Android Keystore を使い保存する。release.sh が wan_test.go も実行する。配布前にはテスト用の HTTPS 終端を挟んで android/WanProbe.java を実行し、WAN トークン、ローカル証明書、テスト用キーを配布物から除外する。

## 音声合成 (1.3)

生成済み音声のキャッシュを使わずに出だしと全生成時間を分けて記録し、PCM も比較する。Linux の --threads は 1〜32 の範囲でテストできる。

## 返答の進捗表示（1.4）

progress.js と bar.html、talk.css が現在の工程と最初の音声ブロック再生までの時間を表示する。時間の起点は発話終了通知。合成スレッドからは port/src/progress.h の SpeechProgress を通じて工程の変化を通知する。標準の合成 API は生 PCM を維持し、progress が true の場合だけ S・A・E フレームを送る。形式は linux/openapi.yaml に記載。ストリーム形式を変更する場合は progress.test.js と Android の Main.java、Windows・WAN の両方で中断と後方互換性を確認する。

## ストリーミング再生（1.5）

progress と rolling の両方が true の場合、音声合成の結果を複数の A フレームで順次返す。1.4 の進捗クライアントと生 PCM には従来の区切りを維持する。port/src/codec.cpp で低解像度の第1層を一度だけ計算する。第2層以後の入力には、出力区間の前後に各層が必要とする文脈を残す。送信時は境界の重複と末尾の余剰サンプルを除く。各区間の計算開始時に window の進捗を送る。

progress.js の自動再生では最初の window 以後の経過時間と受信済み音声の長さから、次の区間と残りの生成遅れをカバーできるかを推定する。出だし優先では即時、合成完了後では受信を終えてから再生予約する。1.4 の接続先では window が届かないため、従来の区切りで再生する。字幕表示は独立した設定を使う。

KOH_TEST_AVX2=1 で AVX2 を指定する。各列は最初の PCM 受信、自動設定で再生を予約できる時点の推定、全体完了、区間数、推定最大空白秒、PCM の SHA-256 先頭16桁。ここにネットワーク・音声出力・会話 API は含まれない。

## AVX2 での波形生成（1.6）

port/src/kernels/plain.cpp の wideRows は、AVX-VNNI を使わない CPU で入力が 32 の倍数かつ 768 以下、出力が 16 の倍数かつ 384 以下の行列を対象とする。符号付き int8 の値を 16 ビットに符号拡張してペアにし、vpmaddwd で 32 ビットに累積する。量子化尺度と畳み込みの加算順序は維持する。入力変換と Snake を行ごとに処理する。残差ブロックの作業領域はすべての入力を読み終えてから出力として再利用する。AVX-VNNI、AVX-512 は専用の計算を維持する。

ウォームアップ 1 組を除く 8 組の中央値を使う。codec_block2 は表示の 3/4 に相当する。全出力サンプルが一致しないときテストは失敗する。非ストリーミング時の第3段階の合計、波形生成時間、先頭 PCM 受信、全体完了、区間数を記録する。ストリーミング時の進捗は区間単位のため第3段階の合計欄は未計測の 0 になる。全ケースで 1.5 の PCM と比較する。

OS をまたぐ比較では同じ文でも PCM が異なるため、同じ OS、CPU 命令セット、話者、ステップ数の旧版と新版を比較する。

## 声の生成とテキスト処理（1.7）

port/src/kernels/plain.cpp に AVX2 用の pairedLinear、textLinear、scores64、values64 を追加した。pairedRows は 1 タップ、入力 1024 以上で 32 の倍数、出力 384 超で 16 の倍数、AVX-VNNI 非使用時の int8 行列が対象。モデルの重みは 1 係数 1 バイトで保持し、計算中の 512 × 16 係数をスレッドごとに 16 ビットへ展開する。入力は同じ尺度で整数化する。F16 重みのテキスト処理では 4 行の入力で同じ重みを共用する。浮動小数点の積和の順序を維持するため、引き続き -ffp-contract=off でビルドする。

表示順はテキストの準備、2ステップの合成、先頭の音声取得、全体完了、波形生成、区間数。音声は毎回既知の PCM と比較する。実行環境の負荷で変動するため、全工程の計測中は他のビルド・試験を並行させない。

Android の UI テストは Chromium 上で WebView のブリッジを模擬し、通信のテストは Java クライアントと HTTPS 終端を使う。

## 可変長ストリーミングと中断（1.8）

クライアントは自動と出だし優先で progress、rolling、quick を true にする。Windows と Linux が新形式を扱い、Android は接続先に同じリクエストを転送する。1.5〜1.7 のサーバーは quick を無視して window を返す。旧クライアントは quick を省略するので区間の長さと window 通知を維持する。合成完了後に再生する場合は分割方法を変更しない。

port/src/codec.cpp は先頭9フレーム、次に7フレーム、以後19フレームを上限に2フレームずつ伸ばす。末尾は必要な音声の長さに合わせる。第1層のアップサンプリングを2区間単位で行い、各層が必要とする前後の入力を確保する。各区間の ramp 通知から生成時間を測り、progress.js で再生に必要な蓄積量を全区間の締め切りから見積もる。区間の長さを変える場合は JavaScript の上限式、テストと WAN 仕様も更新する。

iro.go はワーカーを起動し、通常の合成要求に checkpoints を付ける。工程通知ごとにサーバーはワーカーに go または stop と改行を送る。ストリームが切断されたときは次の工程で cancelled を読み、プロセスとモデルを再利用する。準備運転と直接呼び出しではこの往復を省略する。port/src/parallel.cpp は処理に実際に参加したスレッドの完了を待ち、処理開始前のスレッドは世代が変われば古いコンテキストにアクセスしない。

実行中は他の高負荷なテストを並行させない。

iro_test.go はサーバーが中断を通知し、直後のリクエストに応答できることを確認する。テスト専用の認証情報、鍵と通信ログは配布しない。

## AI による Live2D 操作（1.9）

connect.go の addAvatar は接続要求に avatar が指定された時だけ move_live2d ツールを追加する。Windows と Android は「AI に表情としぐさを任せる」の設定を接続時に渡す。Linux の WAN と LAN は /connect の JSON 本文をそのまま検証に渡す。既存のクライアントに新しいツールは返さない。

avatar-call.js は応答単位で関数の出力を追跡し、response.done で call_id ごとに一度応答する。Irodori の reply は会話文として既存の発話キューに追加する。空欄なら無言の動作。OpenAI の音声では、音声出力を伴わない関数呼び出しに対して必要な場合だけ tool_choice が none の応答を要求する。割り込み時は未再生のしぐさと継続要求を破棄する。字幕の完了条件より先に再生時刻を判定することで、字幕が遅れる設定でも最初の音声に動きを合わせる。

avatar.js は受け取った表情としぐさが一覧にあるかを確認し、Cubism の beforeModelUpdate で待機姿勢に混ぜる。口の開閉は音量の制御を優先する。プレビューは同じモデルと更新処理を使い、追加のレンダラーや通話接続を作らない。組み合わせを追加する場合は avatar.js、connect.go、linux/openapi.yaml、ガイドとテストを同期する。

release.sh は avatar.test.js で全組み合わせ、発話の同期、割り込み、ツール結果の重複排除、無言動作、通話音声の再開を検証する。Go のテストではサーバーから Realtime に渡す設定も確認する。

## VTuber 風のしぐさ（1.10）

Windows と Android は接続時に avatarVersion を 2 にする。connect.go は avatar が true の場合に限り move_live2d を追加し、バージョンを省いた旧クライアントには従来の候補だけを返す。新しいクライアントには任意の next_gesture も渡す。2つ目のしぐさは同じ表情で再生し、音声合成要求は増やさない。サーバーの列挙値を変更するときは avatar.js と linux/openapi.yaml も更新する。

avatar-call.js の animateTurn は既存の通話処理と同じ周期で動く。録音中は音声区間の長さ、再生中は解析済みの音量を使う。AI 指定のしぐさを優先し、追加の動作には小さな重みをつける。割り込みで発話、予約したしぐさ、アクセントを一緒に取り消す。avatar.js は目と眉から頭、体、髪へタイミングをずらし、拡大率は毎フレーム元の値を基準に計算する。preview の再生は通話開始前に限り、閉じる操作と非表示への切り替えで連続デモを止める。

node avatar.test.js は216通りの組み合わせ、連続動作、中断後の拡大率、話す時と聞く時の自動動作を確認する。

## 常駐アシスタント（1.11）

起動時は hubHome を表示し、通話ボタンで既存のリアルタイム通話を選べる。hub.js は端末内の呼びかけ照合、合図後の発話検出、文字化、意図の判定、返答と読み上げ、15秒の追加入力を管理する。一度の起動に対して最大6発話。マイクの on/off、画面の可視状態、操作の中止を監視し、古いキャプチャの通知や遅れて届いた応答を破棄する。既存のカメラ映像での動き検知、Live2D、Web Audio、Irodori 読み上げを共用する。呼びかけの認識は個人認証には使えない。

hub-core.js はタッチ操作と日本語の定型命令で共用する。保存先は端末の localStorage 内の kohakuAssistant1。アラーム、タイマー、リマインダーには絶対時刻を使い、画面表示中に期限を照合する。再起動時は期限の過ぎた未確認の項目から順番に通知する。画面を閉じた状態での保証はない。記憶と予定の同期、外部デバイスの制御は行わない。カメラの動きは人の識別や在室の証明には使えない。

assistant.go が音声を WAV に変換して OpenAI に送る。文字化の後、端末で処理できる場合は Responses API は呼ばない。自由会話には保存した記憶と直近4往復を送る。AI の提案は専用の型と追加操作だけ許可する。返事の本文を命令として解釈しない。アプリは追加内容を表示し、ユーザーの確認により反映する。/transcribe、/ask は既存の一時 ID と通話許可を使用する。Android は同じ経路で Linux と Windows に対応する。WAN の詳細は linux/openapi.yaml を参照。

bash release.sh がアプリとサーバーをビルドする。これらはローカルのブラウザーテストで OpenAI の応答は模擬する。

## 1.12
手帳の時刻判定・選択と手振り推定は companion-core.js、常駐画面への組込みは companion.js と build.py にあります。node companion.test.js でテストできます。companion.go は画像の検証と出典付き検索、assistant.go は写真と記憶候補を扱います。手帳にサーバー側の定期実行処理はありません。

## 登録なしの呼びかけ判定

Windows と Android の常駐画面、通話の「声で呼ぶ」、無料テストは同じ wake.js を使う。Endpoint が 16 kHz モノラル音声を 20 ms 単位で区切る。短い「ねぇ」の後は 640 ms まで間を許し、通常は 440 ms の無音で判定する。用件の区切りは従来通り 920 ms。

wake-weights.json は Irodori-TTS v5 Small MF と HTS Voice “Mei” の合成音声から作成した固定の分類器。呼びかけと他の名前、似た語、日常会話を用い、速度、残響、雑音を変えて学習した。実行時の学習処理や追加ダウンロードはない。13 次元のケプストラムと相対音量を 72 フレームにリサンプルし、1 次元畳み込み 3 層と全結合層で判定する。重みは層ごとの倍率、バイアスと Base64 の符号付き 8 ビット整数。build.py が両クライアントに埋め込む。

node wake.test.js は合成音声のテスト用ファイル（tests/wake、16 kHz モノラル G.711 μ-law）を実際の発話区切りと分類器に通す。wakea と quickb は「ねぇ、こはく」、otherb は「ねえ、ひなた」、shorta は「こはく」のみ。室内での話者差やテレビの誤検出率は別途実機で確認する。

weather.js は端末から直接 Open-Meteo に接続し、現在と3日分の予報を取得します。Android では常駐画面に対してのみおおよその位置情報を要求します。node weather.test.js で権限拒否、地域指定、取得停止を検証します。
