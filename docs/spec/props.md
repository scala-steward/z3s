# 仕様: `z3s props show` / `z3s props apply`

状態: 検討中（2026-11-27 時点の合意事項をまとめたもの）。実装はまだない。

このファイルは、ヘッダに記録したプロパティを表示・適用する機能の仕様をまとめたものである。別のセッションで改めて検討するため、合意した内容、その根拠、実機で確かめた事実、未決の点を分けて書く。

## 背景

- PR #24 で、バックアップのヘッダに次のキーを追加した（`src/main/scala/dev/capslock/z3s/model.scala` の `Header`）。
  - `zfsVersion`: 送信したホストの `zfs version` の出力（`userland` と、あれば `kernel`）。
  - `properties`: 送信時の dataset のプロパティのうち、source が local か received のもの。名前から `{value, source}` への map。
  - `snapshotProperties`: 送るスナップショットの、同じ範囲のプロパティ。
- 取得には `zfs get -H -p -o property,value,source -s local,received all <name>` を使う。値はスナップショットを作った時点ではなく、送信した時点のもの。
- z3s は `zfs send -p` を使わない。プロパティはヘッダにだけあり、ストリームには入らない。そのため、今の `restore` は受信した dataset にプロパティを設定しない。
  - `-p` を使わない理由の一つ: OpenZFS は、ネイティブ暗号化された dataset を `-p` 付きで送るとき、`-w` か `-U` を要求する（`lib/libzfs/libzfs_sendrecv.c` の `send_iterate_fs()`）。z3s の plain mode では送れなくなる。
- ヘッダは平文で、age で暗号化してもプロパティの値は読める（README に明記済み）。

## 合意したこと

### コマンド

- `z3s props show <snapshot>`: 指定したスナップショットのバックアップのヘッダに記録された `zfsVersion`、`properties`、`snapshotProperties` を表示する。
- `z3s props apply <snapshot> --target <dataset>`: 記録された値を、ローカルの dataset `--target` とその中のスナップショットに `zfs set` で設定する。
- `<snapshot>` は S3 にあるバックアップのスナップショットで、`restore` の引数と同じ指定のしかたにする。ローカルのスナップショットではない。
- `show` は記録された値を表示するだけにする。ローカルの値との比較は `apply --dry-run` に任せる。

### どの値を使うか

- dataset のプロパティは、指定したスナップショットのオブジェクトの `properties` を使う（連鎖の最後のもの）。
- スナップショットのプロパティは、連鎖の中のそれぞれのオブジェクトの `snapshotProperties` を、それぞれのスナップショットに設定する。`--target` にそのスナップショットがなければ飛ばす。

### 適用のしかた

- **原則: 効果が dataset の中で完結するプロパティだけを適用する。** この原則は README にも書く。
- 記録した値の source が received でも local でも、復元先には local として設定する（`zfs set`）。
- 今の値が記録と同じなら設定しない。たとえば zvol の `volsize` は記録されるが、受信すると同じ大きさになるので何もしない。
- 今の値が記録と違えば上書きする。ただし、元の値を必ず標準出力に残す（後述の JSON Lines）。
- 復元先にだけあって記録にないプロパティには触らない（継承に戻したりはしない）。
- 1つの `zfs set` が失敗しても残りを続ける。最後に失敗したものを一覧にし、終了コード 1 で終わる。復元先のプールの空きが足りない、復元先の ZFS が古くてそのプロパティを知らない、などの場合がある。

### 既定で除外するプロパティ

次のどちらかに当てはまるものを、既定では適用しない。

- 値が元のマシンの環境を指している（パス、ネットワーク、名前空間、セキュリティのラベル）。
- 設定した瞬間に dataset の外まで影響する（マウント、ネットワークへの公開）。

| プロパティ | 理由 |
| --- | --- |
| `mountpoint` | 元のマシンの絶対パス。同じマシンに restore すると、元の dataset と同じ場所にマウントしようとしてぶつかったり、既存のディレクトリを隠したりする |
| `sharenfs`、`sharesmb` | 設定した時点でネットワークに公開される。元のマシン向けの公開先の設定のまま公開され、同じマシンでは共有の名前もぶつかる |
| `keylocation` | 元のマシンの鍵ファイルのパス。raw で受信すると `prompt` になる（実機で確認）。違うパスを設定しても鍵を読み込めない |
| `zoned` | Linux で dataset を名前空間に任せるためのもの。元のマシンの構成に依存し、`on` にするとホストからマウントできなくなる |
| `context`、`fscontext`、`defcontext`、`rootcontext` | SELinux のラベル。元のマシンのセキュリティの設定に依存する |

除外しないものと、その理由:

| プロパティ | 理由 |
| --- | --- |
| `canmount` | 除外すると、元が `noauto` や `off` の dataset が復元先で自動でマウントされるようになる。適用したほうが意図しないマウントを防げる |
| `quota`、`reservation`、`refquota`、`refreservation`、`volsize` | 容量の設定で、dataset の中で完結する。空きが足りなければ `zfs set` が失敗し、失敗として報告する |
| `compression`、`recordsize`、`atime`、`readonly` など | dataset の中で完結する。適用するのが本来の目的 |
| ユーザープロパティ（`com.sun:auto-snapshot` など） | ほかのツールが読み、復元先でも自動スナップショットなどが動き出す可能性はある。ただしユーザーが意図して付けたものなので既定では適用し、`--exclude` で外せるようにする |

`--include` と `--exclude` で、除外の一覧を変えられるようにする。

### 出力（JSON Lines）

- `props apply` の標準出力には、1行に1つのプロパティを JSON で書く。人が読むメッセージや警告はすべて標準エラー出力に出す。標準出力をそのまま保存して、後から機械で読めるようにするため。
- 各行は `zfs set` を実行する前に書く。途中で失敗しても、それまでの元の値は残る。
- 形の案:

  ```json
  {"action":"set","dataset":"pool/r","property":"compression","old":{"value":"on","source":"default"},"new":{"value":"zstd","recordedSource":"local"},"backup":{"key":"backups/tank/data@daily-3","createdAt":"2026-11-25T00:00:00Z"}}
  {"action":"same","dataset":"pool/r","property":"atime","old":{"value":"off","source":"local"},"new":{"value":"off","recordedSource":"local"},"backup":{...}}
  {"action":"exclude","dataset":"pool/r","property":"mountpoint","old":{"value":"/pool/r","source":"default"},"new":{"value":"/srv/data","recordedSource":"local"},"backup":{...}}
  {"action":"failed","dataset":"pool/r","property":"quota","old":{...},"new":{...},"backup":{...},"error":"<zfs set のエラー>"}
  ```

  - `action` は `set`、`same`、`exclude`、`failed`。`--dry-run` のときは `set` の代わりに `would-set` を書く。
  - スナップショットのプロパティは、`dataset` に `pool/r@daily-2` のようにスナップショット名を書く。
- 元の値の source も残すのは、元に戻すコマンドが source で変わるため。

  | 元の source | 元に戻すコマンド |
  | --- | --- |
  | `local` | `zfs set prop=元の値` |
  | `default`、または親からの継承 | `zfs inherit prop` |
  | `received` | `zfs inherit -S prop` |

  将来、この出力から元に戻す `z3s props revert <file>` を足せる。今回は作らない。

### バックアップ時の `keylocation` の警告

記録したプロパティに `keylocation` があり（暗号化のルートの場合）、値が `prompt` でなければ、バックアップのときに次のような警告を出す。

```
warning: tank/secret has keylocation=file:///etc/zfs/keys/secret; z3s does not restore it.
         After restoring, set keylocation on the target and load the key.
```

## 実機で確かめた事実

VM（Ubuntu 24.04、OpenZFS 2.2.2）で、ファイルを使った使い捨てのプールに対して確かめた。

### 作成時にしか設定できないプロパティ

`casesensitivity=insensitive`、`normalization=formD`、`utf8only=on` で作った dataset と、`volblocksize=64K` の zvol で試した。

- `zfs get` の source はどれも `-` で、`-s local,received` では記録されない。
- `-p` なしの full のストリームを受信すると、どれも元の値で作られる。
- `zfs recv -o casesensitivity=...` や `-o volblocksize=...` は `invalid property` で受信に失敗する。

したがって、これらは z3s が扱わなくてよい。ZFS の既定と違うときに承認を求める仕組みも要らない。

### ネイティブ暗号化の raw のストリーム（`zfs send -w`、`-p` なし）

| プロパティ | 受信した直後 | 記録されるか |
| --- | --- | --- |
| `encryption`、`keyformat`、`pbkdf2iters` | 元の値のまま | されない（source は `-`） |
| `keylocation` | `prompt`（local） | される（元のマシンのパス） |
| `compression` | `on`（default）。記録した値は戻らない | される |
| ユーザープロパティ | なし | される |

- 受信後の `zfs set` で `keylocation`、`compression`、ユーザープロパティを設定でき、`keylocation` を直せば `load-key` もできる。
- raw のストリームでも、受信時に `-o keylocation=... -o compression=...` を付ければ設定できる。
- `-o encryption=...` は `encryption property 'encryption' cannot be set or excluded for raw streams.` で失敗する。

結論: 記録されるプロパティは、どれも受信した後の `zfs set` で設定できる。

## 未決の点

- `restore` から呼ぶオプション（仮に `--apply-properties`）を設けるか、既定で無効にするか。前の検討では「既定で無効」を勧めた。
- `props show` の出力の形（表、`--json`）。
- ヘッダをインデックスから読むか、オブジェクトの先頭から読み直すか。`status` と同じく、普段はインデックスから読み、`--refresh` でオブジェクトから読み直す案。
- `--recursive` の扱いの細部。`restore --recursive` と同じ木の扱いにする案。
- `properties` のキーがない古いオブジェクトの扱い（警告を出して飛ばす案）と、キーはあるが空の場合との区別。
- JSON Lines の各フィールドの名前と、`backup` に入れる情報の範囲。
- 自宅サーバの OpenZFS のバージョンは未確認。VM の 2.2.2 と違う場合、上の事実が変わる可能性がわずかにある。

## 試験用の VM

- 置き場所: `~/.cache/z3s-zfsvm`（Ubuntu 24.04 の cloud image、差分ディスク `disk.qcow2`、cloud-init の seed、この VM 専用の SSH 鍵）。
- 接続: `~/.cache/z3s-zfsvm/vmssh <command>`（`127.0.0.1:2222` に、ユーザー `probe` で入る）。
- 起動（止まっている場合）: `~/.cache/z3s-zfsvm` で次を実行する。

  ```
  nix shell nixpkgs#qemu -c qemu-system-x86_64 -enable-kvm -cpu host -smp 2 -m 2048 \
    -drive file=disk.qcow2,if=virtio -drive file=cfg/seed.img,if=virtio,format=raw \
    -netdev user,id=n0,hostfwd=tcp:127.0.0.1:2222-:22 -device virtio-net-pci,netdev=n0 \
    -display none -serial file:serial.log -pidfile qemu.pid -daemonize
  ```

- 試験では、`cachefile=none` と altroot（`-R`）を付けたファイルのプールを作り、終わったら名前と vdev のファイルの両方を確かめてから `zpool destroy` する。
