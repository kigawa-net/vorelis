# ノード障害時の対応（MariaDB が載っているノードが落ちた場合）

Vorelis のメタデータは単一の MariaDB Pod（`vorelis-db-0`）にあり、RWO の `rook-ceph-rbd` を使う。
Pod が載っているノードが落ちると、**DB に到達できず API・worker・bot が連鎖的に停止する**。
2026-12-01 に `k8s-worker5` と `k8s-worker3` で同じ症状が発生した。

## 症状

```
kubectl --context prod get nodes
  k8s-worker3   NotReady   （lastHeartbeat が古い）

kubectl --context prod -n kigawa-net-vorelis get endpoints vorelis-db
  ENDPOINTS が空

vorelis-api / vorelis-worker のログ:
  PoolInitializationException / Can't connect to server
  → liveness 失敗で API が再起動を繰り返す
```

現地（このマシン）からの疎通で切り分ける:

```sh
python3 - <<'PY'
import socket
for port in (22, 10250):
    s = socket.socket(); s.settimeout(3)
    try:
        s.connect(("192.168.1.130", port)); print(port, "open")
    except Exception as e:
        print(port, type(e).__name__)
    finally:
        s.close()
PY
```

- **Connection refused** … ホストは動いているが sshd/kubelet が落ちている（OS 内で停止）
- **Timeout** … ホスト自体が落ちている / 起動中 / ネットワーク断

## 復旧手順

1. コンソール / IPMI でノードを復旧する（電源・カーネル・ディスクを確認）
2. `kubectl --context prod get nodes` で `Ready` を確認
3. `kubectl --context prod -n kigawa-net-vorelis get endpoints vorelis-db` に IP が戻るのを待つ
4. API / worker の Pod が `Running` に戻るのを確認（CrashLoop のバックオフで自動復帰）
5. `curl https://vorelis.kigawa.net/healthz` と一覧表示を確認

## やってはいけないこと

- **`kubectl delete pod vorelis-db-0` で別ノードへ動かそうとしない**。ノードがまだボリュームを掴んでいる可能性があり、
  RBD の multi-attach で DB が壊れる危険がある。ノードを fencing（電源断など）してからにする。
- ノードが戻る前に Deployment をいじらない（DB が無いので何をしても起動しない）。

## 恒久対策（未実施）

- **MariaDB の HA 構成**（operator の `replicas: 3` + レプリケーション）。単一 Pod が単一障害点になっている。
- ノードの再起動原因の特定（worker5 は 15 日で 5 回 NotReady）。
- DB のバックアップは [backup-restore.md](backup-restore.md) の手順（CronJob は稼働中）。ノード喪失時はリストアで復旧する。
