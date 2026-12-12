# security-crypto 迁移第二步：TorLocalStore（1.7.42）

## 背景
1.7.41 已把 AgeKeyStore 迁到 Keystore AES-GCM（新写 `age_keys_v2`、
`enc:v1:` 口径、旧 `age_keys` 双读排水）。只剩 TorLocalStore 反射用
EncryptedSharedPreferences（`tor_bridges_encrypted`）存 Tor 自定义桥接，
靠 :service 运行时传递 security-crypto 依赖。

## 本版做
- TorLocalStore 同法迁移：新写走普通 SharedPreferences
  `tor_bridges_v2`，值 = `enc:v1:` + Base64(iv || AES-256-GCM)，
  Keystore 密钥别名 `tuxundl_tor_bridges`（与 Age/Source 同构造，
  各自独立别名，互不牵连）。
- 旧 `tor_bridges_encrypted` 双读+排水：新店无值时读旧店，
  迁入新店、读回验等后才删旧值；失败保留旧值下次重试，
  绝不降级明文。旧店文件不存在（全新装/已排空）不打开旧库。
- 明文遗留（1.7.28 前 `tor_local_store` 里的 bridges）沿用原
  排水逻辑，目标改为新店，读回验等才删明文。
- API 21/22 边界不变：Keystore AES 需 API 23+，旧设备桥接
  继续存明文 preferences（原行为）。
- Keystore 不可用时：读回退旧店/明文现存副本，写失败不丢
  用户刚输入的桥接——与原行为一致地落明文并在下次成功打开
  时迁移删除（原 TorLocalStore 既有边界，不收紧也不放宽）。

## 本版不做（与原计划的偏差，写明原因）
- **不删 security-crypto 依赖与两处 overrideLibrary。**
  排水读旧 EncryptedSharedPreferences 必须有这个库在运行时：
  本版同版删库，从 1.7.40 及以前直升本版的用户，存量 Tor
  桥接和 Age 密钥（Age 排水同样靠它）将读不出来，等于丢数据。
  AgeKeyStore 第一步也是同理保留。
- 下一步（1.7.43 或其后）：Tor+Age 两处排水都已随版发布一轮后，
  删依赖、删两处 overrideLibrary、删两处旧店读者，
  重跑 verification-metadata GenerateAndroid 并提交。
  跳版尾巴（隔多版直升）届时仍有取舍，删库版发布说明需写明
  先升一版过渡。

## 不动
- 地区选择存储、桥接增删语义（去重、50 条上限）、UI 样子。
- verification-metadata：依赖未增删，无需重跑。

## 真机待验
- 覆盖装后旧桥接还在、能连 Tor；新增/删除桥接重启后还在；
  清除桥接不复活；全新装加桥接正常。
