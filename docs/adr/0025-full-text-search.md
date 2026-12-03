# ADR 0025: 文字起こし・議事録の全文検索（LIKE 方式）

## 状況

AI-05 として、文字起こしセグメント（`transcript_segments.text`）を Guild 単位で検索したい。
対象言語は主に日本語で、DB は MariaDB 11.8。
AI から議事録（`summaries.text`）を探せるようにしたいという要望があり、同じ方式で議事録検索を追加した。

- MariaDB の `FULLTEXT` 既定パーサーは空白区切りで単語を切るため、分かち書きの無い日本語では実質使えない。
- `ngram` パーサーは MySQL のみで MariaDB には無い。
- 外部検索エンジン（Meilisearch 等）の導入は今回のスコープ外。

## 決定

`LIKE '%語%'` による部分一致検索を採用する。**この方式は索引が使えず、`transcript_segments` を（Guild で絞った後に）走査する。**
件数が小さい間だけ成立する暫定実装で、置き換えを前提に `SearchRepository` インターフェースを切る。

### 仕様

- `SearchRepository.search(guildIds, query, limit, offset)`。実装は `MariaDbSearchRepository`。
- `transcript_segments → transcripts → recording_sessions` を結合し、`recording_sessions.guild_id IN (...)` で絞る。
- 並びは セッション開始時刻の新しい順、セグメント開始時刻の昇順（同値は id で安定化）。
- 検索語は前後空白を除き 1〜100 文字（コードポイント数）。範囲外は API で `400`、MCP で `invalid_argument`。
- 大文字小文字・アクセントは DB の照合順序に従う（既定は区別しない）。
- **対象件数の上限**: `offset + limit` の最大値を 200（`VORELIS_SEARCH_MAX_RESULTS` で変更可）に制限し、超える分は返さない。
  API の `limit` は 1〜100（既定 50）、MCP の `limit` も 1〜100（既定 50）。上限により 1 リクエストの走査・転送量を抑える。
  ただし LIKE 自体は一致行を探すため、Guild 内の総セグメント数に比例する負荷は残る（`LIMIT` で一致が揃えば早期終了する）。
- 返却項目: `recordingId`, `transcriptId`, `segmentId`, `startMillis`, `endMillis`, `text`, `userId`。

### 議事録検索の追加

- `SearchRepository.searchSummaries(guildIds, query, limit, offset)`。実装は同じ `MariaDbSearchRepository`。
- `summaries → transcripts → recording_sessions` を結合し、`recording_sessions.guild_id IN (...)` で絞る。
- 並びは セッション開始時刻の新しい順、議事録の作成日時の新しい順（同値は id で安定化）。
- 検索語の検証・上限・エスケープ・Guild スコープは文字起こし検索と同じ。
- 返却項目: `recordingId`, `transcriptId`, `summaryId`, `excerpt`, `model`, `createdAt`。
  `excerpt` は一致箇所の前後 120 文字を含む抜粋（最大 300 字、範囲外は `…` で省略）で、全文転送を避けるためのもの。
  全文は `GET /recordings/{id}/summary`（API）・`get_summary`（MCP）で取得する。
- API は `GET /api/v1/search/summaries`、MCP は `search_summaries` ツール、Web は `/search?type=summaries`（文字起こし/議事録の切り替え）で公開する。
  監査ログ・アプリログに検索語を出力しない点も文字起こし検索と同じ。

### セキュリティ

- **Guild スコープ**: 検索は常に呼び出し元の Guild の内部 UUID で絞る。API は `guildId` 必須でセッションの所属 Guild かを検証し（非メンバーは `403`）、
  MCP は許可リスト外の Guild を `forbidden` にする。他 Guild の行は結合条件で除外され、返らない。管理権限は不要（メンバーなら閲覧可。録音詳細・文字起こしの閲覧権限と同じ）。
- **エスケープ**: 検索語は SQL にバインドパラメーターで渡し、LIKE のワイルドカード `%` `_` とエスケープ文字を `!` でエスケープして `ESCAPE '!'` を指定する。
  バックスラッシュではなく `!` を使うのは、`ESCAPE '\'` が `NO_BACKSLASH_ESCAPES` の有無で解釈が変わるため。バックスラッシュは通常文字として扱う。
- 検索語は監査ログ・アプリログに出力しない。Web は強調表示を React 要素（`<mark>`）で行い、HTML を挿入しない。

## 将来の置き換え

件数増加や検索品質（形態素・順位付け・複数語）が問題になったら、`SearchRepository` の実装を差し替える。候補:

- MariaDB Mroonga（日本語の全文検索。DB 側の導入が必要）
- Meilisearch（別サービス。セグメントの同期と Guild 単位のアクセス制御が必要）
- MySQL ngram（DB を MySQL に変える場合）

API・MCP・Web は `SearchRepository` と応答形式にのみ依存するため、差し替えで影響しない。

## 残る制約

- 索引が無く、検索は Guild 内セグメントの総数に比例して遅くなる。
- 順位付け・複数語（AND/OR）・ページ総数は無い。語は単一の部分文字列として扱う。
- 上限（既定 200）を超える結果にはページングで到達できない。
- 分割された発話をまたぐ語は一致しない（セグメント単位で検索する）。
