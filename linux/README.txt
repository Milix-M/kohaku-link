こはく Link 2.0.0   Linux 音声サーバー

■ 手帳のバックアップ（任意）
Android の手帳で自動保存を始めた場合だけ、端末で暗号化した手帳とプロフィールを保管します。Linux の保存先は通常 ~/.config/kohaku-link/memory-v2/ です。1件2 MiB、最大32件までで、同じ手帳は最新の1世代を保管します。サーバーを移行する場合は停止してこのディレクトリもコピーします。
復元にはアプリで表示した43文字の復元キーと、同じ保管先への接続が必要です。復元キーはサーバーには保存しません。複数端末で同じ手帳を同時に更新すると、競合で保存を停止します。古い端末からの自動保存を先に止めてください。
WAN では POST /v1/memory/archive、LAN では POST /archive を使います。ペアリングまたは WAN 認証は必須です。--calls なしで使えます。リバースプロキシで本文を制限する場合、この経路は 3 MiB 以上を許可してください。リクエスト本文をログに残さないでください。

■ 写真と調べもの
写真の相談と調べものには --calls と API キーが必要です。明示的に送信した写真・質問や調査依頼はサーバー経由で OpenAI に転送します。これらは通話と同様に API 利用料がかかります。

■ 常駐アシスタント
音声認識と自由会話には --calls と OpenAI のキーが必要です。端末で検出した一発話をサーバーから OpenAI に送信します。自由会話では設定で許可した記憶と直近のやり取りも送信します。待機は端末内で処理します。予定と記憶は端末に保存します。タイマーの管理に Linux のスケジューラーは使いません。
WAN の一発話用 API は /v1/assistant/transcribe と /v1/assistant/ask です。認証と一時 ID の扱いは openapi.yaml を参照してください。

外出先からの接続は同梱の WAN.txt を参照してください。以下は LAN モードの手順です。

■ 動作条件
Linux x86_64、AVX2、FMA、F16C 対応 CPU。GPU、デスクトップ環境、ブラウザ、Python、Wine は不要です。AVX-512 VNNI 対応 CPU では自動で高速な処理を選びます。ARM / Raspberry Pi 用のバイナリではありません。
音声モデルは別途約1.65 GB、実行中のメモリにも数 GB の余裕が必要です。一般ユーザーで起動してください。

■ 1.2〜1.12 から更新する場合
サービスまたは旧プロセスを停止してからバイナリを入れ替えます。キャッシュと接続設定を引き継ぐため、以前と同じユーザーで起動します。モデルを手動指定していた場合は同じ --model 設定を使います。ユーザーサービスの場合は展開先で次を実行します。LAN 使用時は kohaku-wan を kohaku-link に読み替えます。

  systemctl --user stop kohaku-wan
  install -Dm755 kohaku-server ~/.local/bin/kohaku-server
  systemctl --user start kohaku-wan

合成スレッド数は初期設定で最大8です。CPU 数が5以上の場合は少なくとも1つ論理 CPU を残します。--threads 4 で従来と同じ上限の4スレッドに固定できます。1〜32 の範囲で指定でき、CPU やメモリ帯域により少なめの方が速い場合もあります。Android の「速度テスト」で同じ設定を数回試し、出だしと完了を比べてください。

■ 音声合成だけ試す
配布ファイルの保存先で以下を実行します。

  tar -xzf Kohaku-Server-2.0.0-linux-x86_64.tar.gz
  cd kohaku-server-2.0.0
  ./kohaku-server

起動時に同じディレクトリの v5-MF.gguf とキャッシュを確認します。なければ Hugging Face から自動取得します。SHA-256 を検証し、初回の合成を終えたあとで接続用の IP とコードを表示します。起動中は端末を開いておきます。停止は Ctrl+C です。
Android の「こはく Link」を同じ LAN に接続し、アプリの「QR コードを読み取る」で端末の QR を読みます。SSH で端末表示が崩れる場合は「接続情報を手入力」→「自宅の LAN」から IP と16文字のコードを入力してください。接続後に文章を入れて「読み上げ」を押すと、サーバーで合成して Android で再生します。
モデルは通常 ~/.cache/Kohaku-Irodori/Link-Linux-v1/ に置かれます。XDG_CACHE_HOME があればその下です。キャッシュ内の音声エンジンを実行できる環境が必要です。

■ 以前のモデルがある場合
Windows 版で取得済みの v5-MF.gguf は Linux へコピーして再利用できます。Windows PC にしかないモデルは自動転送されません。既存ファイルのパスは --model で指定します。

  ./kohaku-server --model /path/to/v5-MF.gguf --offline --check
  ./kohaku-server --model /path/to/v5-MF.gguf --offline

--check は合成を実行し、待ち受けずに終了します。--offline はモデルの自動取得を停止します。API 通話にはインターネットが必要です。
対象は Irodori-TTS v5 Small MF の Q8_0 モデルです。
https://huggingface.co/sakasegawa/Irodori-TTS-v5-Small-MF-GGUF
ファイル名 Irodori-TTS-1.3B-MF-v5-Q8_0.gguf
SHA-256  4f490910588f6ca63165a397c822f7435d438830bbcbb68b36682c96b163d507

■ 会話を有効にする
音声合成のみが初期設定です。OpenAI Realtime API を使う場合は --calls を付けます。API の利用料がかかります。Linux は Windows の暗号化済みキーを復号できないので、サーバー側で別途キーを設定します。キーを Android に入力する必要はありません。
Bash で下の3行を順に実行します。2行目でキーを入力して Enter を押します。画面にキーは表示されません。端末を閉じたあとも残す必要がなければこの方法が簡単です。

  cd /path/to/kohaku-server-2.0.0
  read -rsp 'OpenAI API key > ' OPENAI_API_KEY && echo
  OPENAI_API_KEY="$OPENAI_API_KEY" ./kohaku-server --calls

終了後は unset OPENAI_API_KEY でシェルから消せます。ファイルに保持したい場合は次の方法も使えます。ファイルは所有者だけが読める平文です。

  install -d -m 700 ~/.config/kohaku-link
  (umask 077 && read -rsp 'OpenAI API key > ' KEY && printf '%s\n' "$KEY" > ~/.config/kohaku-link/api.key)
  chmod 600 ~/.config/kohaku-link/api.key
  ./kohaku-server --calls --key-file ~/.config/kohaku-link/api.key

Android 側では、利用料と音声送信を確認して「通話を開始」を押します。通話時のマイク音声は Android から OpenAI へ送信されます。サーバーは接続手続きと Irodori で読み上げる返事のテキストを処理します。映像は Android 内で処理します。

■ ネットワークと接続解除
表示された IP が Android と違うネットワークの場合は --ip 192.168.1.23 のようにホスト自身の LAN 側 IPv4 を指定します。外部アドレスや 0.0.0.0 は指定できません。選んだアドレスの TCP 18759 だけを使用します。Web 管理画面はありません。同じ信頼できる LAN からの通信を許可し、ルーターのインターネット向けポート開放はしないでください。
通信は TLS で保護し、QR のコードでサーバーの証明書を確認します。最初のアプリ1台に限定します。QR と接続コードを他人に見せないでください。接続コードは再起動ごとに変わります。別の端末を使う場合もサーバーを再起動してください。確実に通話を停止するには Android で「終了」を押し、その後サーバーを停止します。
--pair-file には接続情報を保存する専用ファイルのパスを指定します。標準出力にコードを出したくない場合に使えます。指定先は毎回上書きされます。API キーやモデルとは別のパスを使ってください。

■ 任意の常駐起動
同梱の systemd ユーザーサービスは音声合成のみを有効にします。ターミナルで一度起動確認し、Ctrl+C で停止してから使ってください。

  install -Dm755 kohaku-server ~/.local/bin/kohaku-server
  install -Dm644 kohaku-link.service ~/.config/systemd/user/kohaku-link.service
  systemctl --user daemon-reload
  systemctl --user enable --now kohaku-link
  systemctl --user status kohaku-link
  cat "$XDG_RUNTIME_DIR/kohaku-link/connection.txt"

接続情報は起動処理完了後に表示できます。サービス起動ではバイナリを移動するため、モデルは標準キャッシュに置くか ExecStart に --model と絶対パスを追記します。通話も使う場合は ExecStart の末尾に --calls --key-file %h/.config/kohaku-link/api.key を追加します。変更後は systemctl --user daemon-reload と systemctl --user restart kohaku-link を実行します。停止するには systemctl --user disable --now kohaku-link を実行してください。ユーザーサービスのログアウト時の動作は Linux の設定に従います。
