# 仕様: `z3s props show` / `z3s props plan` / `z3s props apply`

状態: 2026-12-14 の時点で、z3s はこの仕様を実装している。

この文書は、*バックアップ*のヘッダに記録したプロパティを表示し、*復元先 dataset* 及び*復元先スナップショット*のプロパティと比較し、それらに設定する機能の仕様を定める。

## 背景

PR #24 以降、z3s は*バックアップ*のヘッダにプロパティを記録している。しかし、z3s には、記録したプロパティを復元した dataset に設定する手段がない。この機能は、その手段を提供する。

z3s がヘッダに記録しているキーを、次の表に示す（`src/main/scala/dev/capslock/z3s/model.scala` の `Header`）。

| キー | 内容 |
| --- | --- |
| `zfsVersion` | 送信したホストで `zfs version` が出力した値。z3s は、この値を `userland` 及び `kernel` の2つのキーからなる JSON オブジェクトとして記録している。`kernel` は ZFS のカーネルモジュールのバージョンであり、z3s は、カーネルモジュールが読み込まれている場合にのみ `kernel` を記録する。 |
| `properties` | 送信した dataset のプロパティのうち、source が local 又は received のもの。z3s は、これらのプロパティを、プロパティ名から `{"value": <値>, "source": <source>}` という JSON オブジェクトへの map として記録している。 |
| `snapshotProperties` | 送信したスナップショットのプロパティのうち、source が local 又は received のもの。z3s は、これらのプロパティを `properties` と同じ形式の map として記録している。 |

この機能の設計は、ヘッダに関する z3s の次の挙動を前提とする。

- z3s は、これらの値を `zfs get -H -p -o property,value,source -s local,received all <name>` で取得している。z3s が値を取得する時点は、スナップショットを作った時点ではなく、スナップショットを送信する時点である。
- z3s は `zfs send` に `-p` を付けていない。そのため、z3s が送信するストリームはプロパティを含んでおらず、`restore` も受信した dataset にヘッダのプロパティを設定していない。
- z3s が `-p` を付けていない理由の一つは、次のとおりである。
  - OpenZFS が、ネイティブ暗号化された dataset を `-p` 付きで送信する場合に `-w` 又は `-U` を要求し（`lib/libzfs/libzfs_sendrecv.c` の `send_iterate_fs()`）、どちらも使わない plain mode では、z3s がその dataset を送信できなくなるため。
- z3s はヘッダを暗号化していない。そのため、age によるストリームの暗号化の有無にかかわらず、オブジェクトを読める者は誰でもプロパティの値を読める。README はこのことを明記している。
- z3s は、インデックスの各エントリ（`IndexEntry`）にヘッダのすべてのキーを複製している。そのため、z3s は S3 から*バックアップ*のオブジェクトを取得しなくても、インデックスからヘッダを読める。

## 用語

この文書で使う用語を次の表に定義する。

| 用語 | 意味 |
| --- | --- |
| リモート | *バックアップ*を保存している S3 のバケット。 |
| ローカル | z3s を実行し、`restore` がストリームを受信するマシン。 |
| バックアップ | *リモート*にある1つのオブジェクト。*バックアップ*は、1つのヘッダと1つのストリームからなる。 |
| バックアップチェーン | 指定したスナップショットを復元するのに必要なすべての*バックアップ*を、送信した順序で並べたもの。先頭は full の*バックアップ*であり、末尾は指定したスナップショットの*バックアップ*である。`Planner.restoreChain` は、インデックスから*バックアップチェーン*を組み立てている。 |
| 送信元マシン | *バックアップ*を送信したマシン。 |
| 復元先 dataset | `--target` で指定する*ローカル*の dataset。`--recursive` を指定した場合は、その dataset の子孫も含む。 |
| 復元先スナップショット | *復元先 dataset* のスナップショット。 |
| 記録値 | ヘッダの `properties` 又は `snapshotProperties` にある、1つのプロパティの値及び source。 |
| 現在値 | `props plan` 又は `props apply` が比較を行う時点で、*復元先 dataset* 又は*復元先スナップショット*について `zfs get` が返す、1つのプロパティの値及び source。 |
| 除外対象プロパティ | `props apply` が*記録値*を設定しないプロパティ。既定の*除外対象プロパティ*は、「除外対象プロパティ及び設定対象プロパティ」の節で定める。 |
| 設定対象プロパティ | *除外対象プロパティ*以外のプロパティ。`props apply` は、*設定対象プロパティ*の*現在値*が*記録値*と異なる場合に、*記録値*を設定する。 |

## コマンド

`props show`、`props plan` 及び `props apply` の書式を次に示す。

```
z3s props show  <SNAPSHOT> --bucket B --dataset D [--json] [--refresh] [--recursive]
z3s props plan  <SNAPSHOT> --bucket B --dataset D [--target T] [--json]
                [--include P]... [--exclude P]... [--refresh] [--recursive]
z3s props apply <SNAPSHOT> --bucket B --dataset D [--target T] [--json] [--state-dir DIR]
                [--include P]... [--exclude P]... [--refresh] [--recursive]
```

`props show`、`props plan` 及び `props apply` に共通する引数及び動作を、次のとおり定める。

- `<SNAPSHOT>` は、*リモート*にある*バックアップ*のスナップショットの名前（`@` より後ろの部分）である。指定の形式は `restore` の `<SNAPSHOT>` と同じである。
- `--target` を省略した場合、z3s は、`restore` と同じく `--dataset` の dataset を*復元先 dataset* とする。
- z3s はインデックスからヘッダを読む（`restore` と同じく `loadOrCreateIndex` を使う）。`--refresh` を指定した場合、z3s は `status --refresh` と同じく、先に reindex を実行する。
- `restore` は*記録値*を設定しない。この機能は、利用者が `restore` で復元した後に `props plan` で変更の内容を確かめ、`props apply` で*記録値*を設定する、という使い方を想定している。

## `props show`

`props show` は、指定したスナップショットの*バックアップ*1つについて、ヘッダの `zfsVersion`、`properties` 及び `snapshotProperties` を表示する。`props show` は、*バックアップチェーン*のほかの*バックアップ*を表示しない。

- `props show` は、*記録値*と*現在値*を比較しない。この比較は `props plan` が行う。
- `props show` は、既定では人が読むための表を出力する。`--json` を指定した場合、`props show` はヘッダの3つのキーをそのまま JSON で出力する。この扱いは `status --json` と同じである。ヘッダがキーを含まない場合、`props show` はそのキーの値を `null` とする。
- `--recursive` を指定した場合の動作は、「`--recursive`」の節で定める。

## `props plan` 及び `props apply`

`props plan` は、*記録値*と*現在値*を比較し、`props apply` が行う変更を出力する。

`props apply` は、`props plan` と同じ比較を行ったうえで、`zfs set` で*記録値*を*復元先 dataset* 及び*復元先スナップショット*に設定する。`--dry-run` を指定した場合、`props apply` は `props plan` と同じ動作をする。`props show`、`props plan` 及び `props apply` のうち、*復元先 dataset* 及び*復元先スナップショット*を変更するのは `props apply` のみである。

`props apply` は、効果が dataset の内部に限られるプロパティのみを設定する。この方針を README にも記載する。

### 設定する記録値

z3s は、*復元先 dataset* 及び*復元先スナップショット*のプロパティが、次の*記録値*となるよう設定する。

- *復元先 dataset*: *バックアップチェーン*の末尾の*バックアップ*（指定したスナップショットの*バックアップ*）の `properties` にある*記録値*
- *復元先スナップショット*: 名前の `@` より後ろの部分が同じスナップショットの*バックアップ*の、`snapshotProperties` にある*記録値*

*バックアップチェーン*の*バックアップ*に対応する*復元先スナップショット*が存在しない場合、z3s はその*バックアップ*の*記録値*を設定せず、警告を標準エラー出力する。

### 現在値の取得

z3s は、*復元先 dataset* 及び各*復元先スナップショット*について `zfs get -H -p -o property,value,source all <name>` を1回ずつ実行し、*現在値*を取得する。z3s は*記録値*も `-p` を付けて取得しているため、*記録値*と*現在値*を文字列として比較できる。

### 分類

z3s は、*記録値*が存在する各プロパティについて次の表の条件を上の行から順に調べ、最初に当てはまった行の分類を、そのプロパティの分類とする。

| 分類 | 条件 | `props apply` の動作 |
| --- | --- | --- |
| `exclude` | プロパティが*除外対象プロパティ*である。 | `zfs set` を実行しない。 |
| `same` | *現在値*の値が*記録値*の値と等しい。source は比較しない。 | `zfs set` を実行しない。 |
| `set` | 上のどちらの条件にも当てはまらない。 | `zfs set` で*記録値*の値を設定する。 |

- `props apply` が `zfs set` で設定したプロパティの source は、*記録値*の source にかかわらず local である。`zfs set` が、設定したプロパティの source を local にするためである。
- `zfs get` は、*ローカル*の OpenZFS が実装していないプロパティについて、*現在値*を返さない。z3s は、そのようなプロパティを `set` に分類する。その結果、`props apply` がそのようなプロパティに対して実行する `zfs set` は失敗する。
- z3s は、`zfs recv` が受信と同時に*記録値*と同じ値を設定したプロパティを、`same` に分類する。
  - 例: zvol の `volsize` は、`zfs recv` が受信と同時に設定する。

### 記録値が存在しないプロパティ

*復元先 dataset* 及び*復元先スナップショット*のプロパティのうち、*記録値*が存在しないものについては、`props apply` は `zfs set` 及び `zfs inherit` のいずれも実行しない。

### 失敗と終了コード

`props plan` 及び `props apply` が失敗した場合の動作及び終了コードを、次のとおり定める。

- ある `zfs set` が失敗しても、`props apply` は残りのプロパティの処理を続ける。`props apply` は、すべてのプロパティを処理した後、設定に失敗したプロパティの一覧を標準エラー出力し、終了コード 1 で終了する。
- ある*復元先 dataset* 又は*復元先スナップショット*について `zfs get` が失敗した場合、z3s は、その dataset 又はスナップショットのプロパティを比較せず、`zfs get` のエラーを標準エラー出力する。z3s は残りの dataset 及びスナップショットの処理を続け、終了コード 1 で終了する。z3s は、*復元先 dataset* が存在しない場合も、このとおり扱う。
- `props apply` は、`zfs get` 及び `zfs set` がすべて成功した場合、終了コード 0 で終了する。
- `props plan` は、`zfs get` がすべて成功した場合、終了コード 0 で終了する。`props plan` が `zfs set` を実行せず、設定に失敗するプロパティが生じないためである。
- *リモート*又はインデックスの読み込みに失敗した場合、どちらのコマンドも README の定める終了コードで終了する。

## 除外対象プロパティ及び設定対象プロパティ

次の基準のどちらかに当てはまるプロパティを、既定の*除外対象プロパティ*とする。

- 基準1: プロパティの値が、*送信元マシン*の環境（パス、ネットワーク、名前空間、セキュリティのラベル）を指している。
- 基準2: プロパティの値を設定した時点で、その効果が dataset の外（マウント、ネットワークへの公開、プールの空き容量）に及ぶ。

判断が分かれやすいプロパティについて、既定の扱い及びその理由を次の表に示す。z3s は、この表にないプロパティを、既定で*設定対象プロパティ*として扱う。

| プロパティ | 既定の扱い | 理由 |
| --- | --- | --- |
| `mountpoint` | 除外対象とする。 | 値が*送信元マシン*の絶対パスであり、基準1に当てはまるため。 |
| `sharenfs`、`sharesmb` | 除外対象とする。 | 値を設定した時点で dataset がネットワークに公開されるので基準2に当てはまり、値が*送信元マシン*向けの公開先を指すので基準1にも当てはまるため。 |
| `keylocation` | 除外対象とする。 | 値が*送信元マシン*の鍵ファイルのパスであり、基準1に当てはまるため。 |
| `zoned` | 除外対象とする。 | 値が*送信元マシン*の名前空間の構成を前提にしており、基準1に当てはまるため。 |
| `context`、`fscontext`、`defcontext`、`rootcontext` | 除外対象とする。 | 値が*送信元マシン*の SELinux のラベルであり、基準1に当てはまるため。 |
| `reservation`、`refreservation` | 除外対象とする。 | 値を設定した時点で ZFS がプールの空き容量を予約し、同じプールのほかの dataset が使える容量を減らすので、基準2に当てはまるため。 |
| `canmount` | 除外対象とする。 | 値 `off` を設定した時点で ZFS がマウントしている dataset をアンマウントするので、基準2に当てはまるため（「`zfs set canmount` とマウントの状態」を参照）。 |
| `quota`、`refquota` | 設定対象とする。 | 値が dataset 自身の容量の上限を表し、*送信元マシン*の環境を指さず、効果も dataset の内部に限られるので、どちらの基準にも当てはまらないため。 |
| ユーザープロパティ（`com.sun:auto-snapshot` など） | 設定対象とする。 | z3s が値の意味を解釈せず、基準に当てはまるかどうかを判断できないので、ユーザーが意図して付けた値をそのまま設定するため。 |

`--exclude P` は P を*除外対象プロパティ*とし、`--include P` は P を*設定対象プロパティ*とする。どちらのオプションも繰り返し指定できる。同じプロパティが `--include` 及び `--exclude` の両方にある場合、z3s は使い方の誤りとして終了コード 2 で終了する。

## 出力

### 標準出力と標準エラー出力

`props plan` 及び `props apply` は、出力先を次のとおり使い分ける。

- `props plan` 及び `props apply` は、プロパティごとの結果を標準出力する。
- 結果の形式は、既定では人が読むための表とする。
- `--json` を指定した場合、結果の形式は JSON Lines とする。
- どちらの形式でも、1行が1つのプロパティの結果を表す。
- `props plan` 及び `props apply` は、警告、進み具合、設定に失敗したプロパティの一覧などのメッセージを標準エラー出力する。そのため、`--json` を指定した場合、`props plan` 及び `props apply` は JSON Lines のみを標準出力する。

### `props apply` のログファイル

`props apply` は、処理の結果をログファイルに記録する。ログファイルの扱いを次のとおり定める。

- `props apply` は、`--json` の有無にかかわらず、JSON Lines の形式の結果をログファイルに出力する。
- `props apply` は、処理を始める時点で、ログファイルのパスを標準エラー出力する。
- ログファイルのパスは、`<state-dir>/props-apply/<開始時刻>-<識別子>.jsonl` とする（例: `20261129T123456Z-k3f9q.jsonl`）。
  - `<開始時刻>` は、処理を始めた時刻を ISO 8601 の基本形式の UTC で表した文字列である。
  - `<識別子>` は、英小文字及び数字からなる5文字のランダムな文字列である。識別子を英小文字及び数字に限るのは、大文字と小文字を区別しないファイルシステムでも、識別子が異なればパスも異なるようにするためである。
- `props apply` は、ログファイルを排他的に作成する。同じパスのファイルが既に存在する場合、`props apply` は識別子を生成し直す。
- `<state-dir>` は、`backup` と同じく、次の順序で決める。
  1. `--state-dir` の値
  2. 環境変数 `Z3S_STATE_DIR` の値
  3. `$XDG_STATE_HOME/z3s`
  4. `~/.local/state/z3s`（`XDG_STATE_HOME` が未設定の場合）
- `set` に分類したプロパティについては、`props apply` は `zfs set` を実行する前に、`set` の行をログファイルに出力するとともに標準出力する。そのため、`zfs set` の途中でプロセスが止まった場合も、利用者はログファイルから変更前の*現在値*を読める。
- `zfs set` が失敗した場合、`props apply` は、同じプロパティについて `failed` の行を続けて出力する。

### JSON Lines の形式

1行は、1つの*復元先 dataset* 又は*復元先スナップショット*の、1つのプロパティの結果を表す。例を次に示す。

```json
{"action":"set","dataset":"pool/r","property":"compression","old":{"value":"on","source":"default"},"recorded":{"value":"zstd","source":"local"},"backup":{"key":"backups/tank/data@daily-3","createdAt":"2026-11-25T00:00:00Z"}}
{"action":"failed","dataset":"pool/r","property":"compression","old":{...},"recorded":{...},"backup":{...},"error":"<zfs set の標準エラー出力>"}
{"action":"same","dataset":"pool/r","property":"atime","old":{"value":"off","source":"local"},"recorded":{"value":"off","source":"local"},"backup":{...}}
{"action":"exclude","dataset":"pool/r","property":"mountpoint","old":{"value":"/pool/r","source":"default"},"recorded":{"value":"/srv/data","source":"local"},"backup":{...}}
```

各フィールドの意味を次の表に示す。

| フィールド | 意味 |
| --- | --- |
| `action` | プロパティの結果。値は、`set`、`same`、`exclude`（「分類」の節の分類）又は `failed`（`zfs set` が失敗したこと）のいずれかである。`props plan` の出力は、`failed` の行を含まない。 |
| `dataset` | *復元先 dataset* 又は*復元先スナップショット*の名前。z3s は、スナップショットの名前を `pool/r@daily-2` の形で出力する。 |
| `property` | プロパティの名前。 |
| `old` | 比較した時点の*現在値*（`value` 及び `source`）。*ローカル*の OpenZFS がプロパティを実装していない場合、z3s はこのフィールドを出力しない。 |
| `recorded` | *記録値*（`value` 及び `source`）。 |
| `backup` | *記録値*を読んだ*バックアップ*の `key`（`IndexEntry.key`）及び `createdAt`。 |
| `error` | `zfs set` が標準エラー出力した内容。z3s は、このフィールドを `failed` の行にのみ出力する。 |

### 変更を元に戻す方法

z3s は、`old` に `value` のほか `source` も出力する。変更を元に戻すコマンドが `old.source` によって変わるためである。利用者は、ログファイルの `set` の行の `old.source` に応じて、次の表のコマンドで変更を元に戻せる。

| `old.source` | 元に戻すコマンド |
| --- | --- |
| `local` | `zfs set prop=<old.value>` |
| `default` 又は親からの継承 | `zfs inherit prop` |
| `received` | `zfs inherit -S prop` |

`set` の行の後に同じプロパティの `failed` の行がある場合、利用者がそのプロパティを元に戻す必要はない。そのプロパティの値が変わっていないためである。

この仕様は、ログファイルから変更を元に戻すコマンド（`z3s props revert <file>`）を定めない。

## `--recursive`

`--recursive` を指定した場合の動作を、次のとおり定める。

- `props show`、`props plan` 及び `props apply` は、`restore --recursive` と同じ範囲の dataset を処理する。z3s は、`--dataset` の dataset 及びその子孫のうち*リモート*に*バックアップ*が存在するものを、親から子の順に処理する。z3s は、各 dataset の*記録値*を、`--target` の下の同じ相対パスにある*復元先 dataset* に設定する。
- `<SNAPSHOT>` の*バックアップ*が存在しない dataset については、z3s は何も処理せず、警告を標準エラー出力する。
- z3s が親から子の順に処理する理由は、次のとおりである。
  - 子のヘッダが親から継承した値を含んでおらず、親の*記録値*を先に設定しなければ、子が継承する値が送信した時点の値と一致しないため。
- ある dataset で `zfs set` が失敗しても、`props apply` はその dataset の子孫を処理する。子のプロパティの設定が、親の設定の成否に依存しないためである。
- `props plan` 及び `props apply` は、すべての dataset の結果を1つの出力及び1つのログファイルにまとめる。各行の `dataset` は、その行の*復元先 dataset* 又は*復元先スナップショット*を表す。
- `props show` は、dataset ごとに `<SNAPSHOT>` の*バックアップ*1つを表示する。表の形式では、`props show` は dataset ごとに見出しを付ける。`--json` を指定した場合、`props show` は dataset の名前から表示内容への map を出力する。

## 記録値が存在しない古いバックアップ

PR #24 より前の z3s が作成したヘッダは、`properties` 及び `snapshotProperties` のキーを含まない。z3s は、このような*バックアップ*を次のとおり扱う。

- *バックアップチェーン*の末尾の*バックアップ*のヘッダが `properties` のキーを含まない場合、z3s は*復元先 dataset* の*記録値*を設定せず、警告を標準エラー出力する。
- ある*バックアップ*のヘッダが `snapshotProperties` のキーを含まない場合、z3s はその*バックアップ*に対応する*復元先スナップショット*の*記録値*を設定せず、警告を標準エラー出力する。
- キーの値が空の map であることは、送信した時点で記録すべきプロパティがなかったことを表す。この場合、z3s は何も設定せず、警告も出力しない。
- いずれの場合も、z3s は終了コードを変えない。

## 既知の制限

この機能には、次の制限がある。

- z3s は、`--dataset` の dataset より上の dataset から継承した値を記録していない。z3s が `-s local,received` で値を取得しているためである。たとえば、`tank` の `compression` が local の `lz4` であり、`tank/data` がその値を継承している場合、*復元先 dataset* は `compression` の値を*復元先 dataset* の親から継承する。記録する範囲を広げるかどうかは、別に検討する。
- *記録値*は、スナップショットを作った時点ではなく、送信した時点の値である。
- `refreservation` は既定の*除外対象プロパティ*である。そのため、既定では、z3s が復元した zvol は容量を予約しない（sparse な）zvol のままである。利用者は、`--include refreservation` を指定すれば、送信した時点の予約を設定できる。

## バックアップ時の `keylocation` の警告

*記録値*が `keylocation` を含み（暗号化のルートの場合）、その値が `prompt` でない場合、`backup` は次のような警告を標準エラー出力する。`keylocation` は既定の*除外対象プロパティ*である。そのため、利用者が*復元先 dataset* の `keylocation` を設定する必要がある。

```
warning: tank/secret has keylocation=file:///etc/zfs/keys/secret; z3s does not restore it.
         After restoring, set keylocation on the target and load the key.
```

## 実機で確かめた事実

VM（Ubuntu 24.04、OpenZFS 2.2.2）上で、ファイルを vdev にした使い捨てのプールを使って、次の事実を確かめた。

### 作成時にしか設定できないプロパティ

`casesensitivity=insensitive`、`normalization=formD` 及び `utf8only=on` で作った dataset 並びに `volblocksize=64K` の zvol を使って、次の事実を確かめた。

- これらのプロパティについて `zfs get` が返す source は、どれも `-` である。そのため、`-s local,received` で値を取得している z3s は、これらのプロパティを記録していない。
- `-p` を付けずに送信した full のストリームを受信すると、ZFS はどのプロパティも元の値にして dataset を作る。
- `zfs recv` に `-o casesensitivity=...` 又は `-o volblocksize=...` を付けると、`zfs recv` は `invalid property` で失敗する。

したがって、z3s はこれらのプロパティを扱う必要がない。

### ネイティブ暗号化の raw のストリーム（`zfs send -w`、`-p` なし）

raw のストリームを受信した直後のプロパティの値と、z3s がそのプロパティを記録しているかどうかを、次の表に示す。

| プロパティ | 受信した直後の値 | z3s が記録しているか |
| --- | --- | --- |
| `encryption`、`keyformat`、`pbkdf2iters` | 元の値と同じである。 | 記録していない。source が `-` である。 |
| `keylocation` | `prompt` である（source は local）。 | 記録している。*記録値*は*送信元マシン*のパスを指す。 |
| `compression` | `on` である（source は default）。元の値には戻らない。 | 記録している。 |
| ユーザープロパティ | 存在しない。 | 記録している。 |

受信した後にこれらのプロパティを設定できるかどうかについて、次の事実を確かめた。

- 受信した後、`zfs set` で `keylocation`、`compression` 及びユーザープロパティを設定できる。`keylocation` を正しいパスに設定すれば、`zfs load-key` も成功する。
- raw のストリームでも、`zfs recv` に `-o keylocation=... -o compression=...` を付ければ、受信と同時にそれらを設定できる。
- `zfs recv` に `-o encryption=...` を付けると、`zfs recv` は `encryption property 'encryption' cannot be set or excluded for raw streams.` で失敗する。

以上から、z3s が記録しているプロパティは、どれも受信した後に `zfs set` で設定できる。

### `zfs set canmount` とマウントの状態

`zfs set canmount=...` を実行する前後で、dataset の `mounted` の値を比べた。結果を次の表に示す。

| 変更 | 実行する前の `mounted` | 実行した後の `mounted` |
| --- | --- | --- |
| `on` → `off` | `yes` | `no` |
| `noauto` → `off` | `yes` | `no` |
| `on` → `noauto` | `yes` | `yes` |
| `noauto` → `on` | `yes` | `yes` |
| `off` → `on` | `no` | `no` |
| `noauto` → `on` | `no` | `no` |
| `off` → `noauto` | `no` | `no` |

- `zfs set canmount=...` は、どの値を設定した場合も dataset をマウントしない。
- `zfs set canmount=off` は、マウントしている dataset をアンマウントする。
- `restore` は `zfs recv` に `-u` を付けていない（`Zfs.scala` の `recv`）。そのため、`restore` が受信した dataset を、`zfs recv` がマウントする。

## 試験用の VM

試験用の VM の使い方を次に示す。

- VM のファイルは `~/.cache/z3s-zfsvm` にある。このディレクトリには、Ubuntu 24.04 の cloud image、差分ディスク `disk.qcow2`、cloud-init の seed 及びこの VM 専用の SSH 鍵がある。
- VM には `~/.cache/z3s-zfsvm/vmssh <command>` で接続する。このスクリプトは、ユーザー `probe` で `127.0.0.1:2222` に接続する。
- VM が止まっている場合は、`~/.cache/z3s-zfsvm` で次のコマンドを実行して起動する。

  ```
  nix shell nixpkgs#qemu -c qemu-system-x86_64 -enable-kvm -cpu host -smp 2 -m 2048 \
    -drive file=disk.qcow2,if=virtio -drive file=cfg/seed.img,if=virtio,format=raw \
    -netdev user,id=n0,hostfwd=tcp:127.0.0.1:2222-:22 -device virtio-net-pci,netdev=n0 \
    -display none -serial file:serial.log -pidfile qemu.pid -daemonize
  ```

- 試験では、`cachefile=none` 及び altroot（`-R`）を付けて、ファイルを vdev にしたプールを作る。試験が終わったら、プールの名前及び vdev のファイルの両方を確かめてから `zpool destroy` を実行する。
