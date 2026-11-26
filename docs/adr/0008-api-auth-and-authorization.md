# ADR 0008: 管理 API の認証と認可

状態: 採用（Phase 04）

## 認証

Ktor API は Discord OAuth2 の認可コードフローを使用する。要求するスコープは
`identify`（ユーザー ID）と `guilds`（所属 Guild の ID）。ログインが完了した時点で、
Discord から取得した Guild ID と MariaDB に登録済みの Guild を照合する。セッションと
`/api/v1/me` には照合結果の DB UUID を入れ、以降の `guildId` パラメータにも同じ UUID を使う。

ログインごとにランダムな PKCE verifier を生成し、S256 challenge を Discord に送る。
5 分有効な HMAC 署名付き state は challenge とログイン後の遷移先を保持する。
verifier は HttpOnly、SameSite=Lax の Cookie に保存し、コールバックで state の署名、期限、
Cookie から再計算した challenge を検証する。検証を通ったコールバックは Cookie を削除し、
コードと verifier を Discord に渡す。ブラウザでログインをやり直すと verifier Cookie が更新される。
コールバック URI は設定された公開オリジンで固定する。ログイン後の遷移先は同じオリジンの
ルート相対パスに限定する。 [Discord OAuth2](https://github.com/discord/discord-api-docs/blob/main/developers/topics/oauth2.mdx)

ブラウザには 8 時間有効なセッションを HttpOnly、SameSite=Lax の Cookie で発行する。
HTTPS が既定で Secure を有効にし、Secure 時は Cookie 名に `__Host-` を付ける。
セッションはユーザー ID、Guild UUID の集合、有効期限、ランダムな nonce を含む JSON payload
と HMAC-SHA256 署名からなる。両者をパディングなしの Base64URL でエンコードし、ピリオドで
連結する。署名は定数時間で比較し、state とセッションの署名用途を分離する。セッションが
1 個の Cookie に収まらない場合は分割し、再結合したトークン全体を検証する。
同じセッショントークンを `Authorization: Bearer` にも使用できる。Authorization ヘッダーを
送信した場合はその値を優先する。Discord のアクセストークンはログイン処理中にのみ使用する。

## 認可とエラー

- セッションが欠けているか無効な場合は `401` を返す。
- 録音一覧やチャンネル一覧で指定された Guild UUID がセッションに含まれない場合は、
  DB 上の存在に関係なく `403` を返す。
- 録音 ID で取得する詳細とダウンロードでは、存在しない録音と権限外の録音に同じ `404` を
  返す。エクスポート ID が対象の録音に属さない場合も `404` を返す。
- ダウンロード URL は認可の後に発行し、5 分間有効とする。発行済み URL を持つクライアントは
  有効期限内に S3 から直接取得できる。

## 制約

- セッションの個別失効と Discord 所属の再確認は未実装。ログアウトはブラウザのセッション
  Cookie を削除する。コピーされたセッショントークンとログイン時の所属情報は期限まで有効。
- 認可は Guild の所属単位。Discord のロールやチャンネル権限では絞り込まない。
- API 側のレート制限は未実装。
- CSRF 対策は、ログイン時の state と verifier Cookie の照合、SameSite=Lax、ログアウトの
  `Origin` 照合とクロスサイトの `Sec-Fetch-Site` の拒否に限る。ブラウザ以外のクライアントの
  ため、両ヘッダーの省略を許容する。録音やエクスポートを変更するルートは提供しない。
- セッションの payload は署名付きの平文。アプリのアクセスログは HTTP メソッドとステータスに
  限定し、URL のクエリ、Authorization、Cookie、Discord のトークンを記録しない。
