# 播放链接与边播边缓存：续播卡顿问题交接

> 本文脱敏记录 ToAsmr 主工程中「播放链接」相关逻辑，以及真机复现的续播卡顿问题，供接手 agent 定位与修复。
> 所有真实域名、作品 ID / 标题 / 路径、鉴权 token、端口、缓存 id 均以占位符替代（形如 `<CDN_HOST>`）。

## 0. 环境

- 主工程：`ArcaneIntellectApp`（Android / Kotlin + Compose）
- 相关模块：`player/`、`data/audio/`、`data/prefs/`、`data/download/`
- 播放器：Android `MediaPlayer`，数据源分「HTTP 流」与「本地文件」两种
- 日志来源：App 内「设置 → 关于 → 网络日志」（`HttpLog`）

## 1. 播放链接的完整链路（脱敏）

### 1.1 URL 来源

`Track.mediaStreamUrl` 是音频流绝对地址，由服务端 `/api/works` 返回，形如：

```
https://<CDN_HOST>/media/stream/<DATE>/<WORK_ID>/<QUALITY>/<TRACK_PATH>.mp3
```

- 服务端已带鉴权参数；缺失时按 `hash` 通过 `api.streamUrl(hash, token)` 兜底构造。
- 字段定义 `Models.kt:96`；兜底 `AsmrRepository.kt:490-533`；构造 `AsmrOneApi.kt:435`。

### 1.2 URL 规范化

文件树按 RJ 号落盘缓存、跨主机复用，读出时统一 `rebaseMediaHosts(host)`：把相对地址 `/media/...` 改写到当前 host，CDN 绝对地址保持不变（`Models.kt:698-731`）。
旧版本「统一模式」曾把 `/media/...` 改写到 API 主机导致 404，已在 `PlaybackSessionStore` 的版本号机制中作废（v2）。

### 1.3 起播分支决策（`AudioController.startCurrent`，:640-740）

优先级从高到低：

1. **已下载文件**：`DownloadSources.localFileFor(workId, track.path)` 命中 → `p.setDataSource(localFile.absolutePath)`
2. **完整缓存**：`<id>.audio` 存在且 `isFile && length()>0` → `p.setDataSource(completeCache.absolutePath)`（本次新增，见 §4.4）
3. **否则**：`playbackUrlFor(url)` → `p.setDataSource(<代理URL>)`

### 1.4 本地代理 URL 构造（`LocalAudioProxy.localUrlFor`，:109-114）

```
http://127.0.0.1:<PORT>/audio/<id>?src=<BASE64URL(upstreamUrl)>
```

- `<PORT>`：启动时 `ServerSocket(0, ...)` 随机分配（:77-79），**进程重启后必然变化**
- `<id>`：`AudioCacheStore.idFor(upstreamUrl)` = `SHA256(url).hex` 前 32 字符（:379-385）
- `src`：上游 URL 的 Base64URL 编码（无 padding），代理在 `parseTarget` 反解（:367-384）

### 1.5 代理请求处理（`handleClientInner`，:128-177）

1. 解析请求行与 `Range` 头
2. 若 `<id>.audio`（完整缓存）存在 → `serveFromFile` 直接读磁盘（含 Range 支持），日志 `代理命中完整缓存`
3. 否则 → `streamFromUpstream` 走上游，同时按「顺序」规则写缓存

## 2. 边播边缓存机制

### 2.1 文件布局（`AudioCacheStore`）

```
<cacheDir>/audio_cache/
  <id>.part    顺序追加的连续前缀（可能不完整）
  <id>.audio   完整缓存（字节数 == 上游总长后由 .part 改名）
  index.json   元数据（url / total / lastAccessed）
```

### 2.2 顺序写规则（核心约束，`LocalAudioProxy.kt:271-278`）

```kotlin
val cacheable = !store.isComplete(id)
val writeOffset = if (cacheable) store.cachedBytes(id) else -1L
if (writeOffset < 0 || actualStart != writeOffset) {
    // 非顺序 → 只透传，不写缓存
}
```

- 只有当请求起点 `actualStart` **恰好等于** `.part` 当前长度时才写盘
- 目的：杜绝随机偏移写入造成 `.part` 空洞，否则「文件长度」无法反映真实完整性，会把残缺文件误判为完整（静默数据损坏）
- 代价：**任何 seek 到缓存末尾之后的请求都不会落盘**

### 2.3 完整性判定

`finalizeIfComplete`（:132-158）：仅当 `.part.length() == expectedTotal` 才改名为 `.audio`，否则删除 `.part`。

### 2.4 单曲上限

`TrackCacheLedger`：默认 128MB（`AudioCachePolicy.DEFAULT_PER_TRACK_MB`），用户可配。

## 3. 会话恢复（冷启动）

- `MainActivity.onStop()`（:225-229）→ `AudioController.persistSession(synchronous=true)` → `PlaybackSessionStore.save`：只保存作品 / 曲目 / 位置 / 时长等展示信息（:45-69）
- 冷启动 `restoreSession()`（:248-265）：恢复 `positionMs`，但 `isPrepared=false`、`isPlaying=false`
- 点继续 `resume()`（:368-400）：`!isPrepared` 分支 → `startCurrent()` → `prepareAsync`
- `onPrepared`（:758-789）：`start = positionMs` → `mp.seekTo(start)` → 触发 `Range: bytes=<start>-`

**关键**：进程重启后 MediaPlayer 缓冲全部丢失，磁盘上只剩 `.part`。

## 4. 问题描述

### 4.1 现象

- 现象 A：播放中「暂停 → 继续」，卡数秒
- 现象 B：播放一段后关闭 App，重开点「继续」，卡数秒
- 用户认知「作品已完整缓存」，但日志显示该曲只有约 15% 的 `.part`

### 4.2 日志证据（脱敏）

```
01:51:21.413  音频缓存代理已启动：127.0.0.1:<PORT>  已缓存 62 首
01:51:22.792  开始播放：<TRACK_TITLE>  地址=本地代理(<PORT>)       ← 未命中完整缓存直读
01:51:22.807  代理 GET /audio/<ID>?src=<BASE64>  Range=(无)
01:51:23.214  代理非顺序读取（request=全文 actual=0 part=3624622）→ 只透传，不写缓存
01:51:23.354  代理 GET /audio/<ID>?src=<BASE64>  Range=bytes=12555648-
01:51:23.461  代理转发失败：Connection reset
01:51:23.908  代理非顺序读取（request=12555648- actual=12555648 part=3624622）→ 只透传，不写缓存
01:51:24.414  代理转发 256KB（未走缓存）
01:51:24.893  代理 GET ... Range=bytes=12555648-
01:51:25.035  代理转发失败：Broken pipe
01:51:25.862  代理 GET ... Range=bytes=1539887-
01:51:28.749  代理转发 11013KB（未走缓存）
```

数值换算：`.part` = 3,624,622 B ≈ 3.45MB；seek 位置 = 12,555,648 B ≈ 11.97MB；末次转发 ≈ 10.75MB；推算全长 ≈ 22MB → 缓存完成度约 15%。
`<ID>` 已验证等于 `SHA256(<upstreamUrl>)[:32]`，排除 id 算错。

### 4.3 根因

1. 该曲没有完整 `.audio`，只有残缺 `.part`，所以 §1.3 的直读分支不命中，仍走代理。
2. 代理只对完整 `.audio` 从磁盘 serve；残缺 `.part` 只用于「顺序判定」，**永远不会 serve 给播放器**。
3. 冷启动 / seek 后请求位置（≈12MB）≠ `.part` 长度（3.45MB）→ 判「非顺序」→ 只透传、不写缓存。
4. 每次续播都重新连接上游 `<CDN_HOST>`，该连接不稳定（`Connection reset` / `Broken pipe` 反复），MediaPlayer 重试 2~3 轮，耗时约 6 秒。
5. 续播数据不落盘 → 缓存永远停在 3.45MB → **每次重开都重演**，问题不自愈。

### 4.4 已尝试修复与为何无效

已改 `AudioController.startCurrent`：增加「完整缓存直读」分支，命中日志标记 `地址=本地完整缓存`。
但真机日志仍是 `地址=本地代理` —— 因为该曲没有完整 `.audio`，分支根本没命中。该修复对「真·完整缓存」有效，对本案无效。

## 5. 待修复方向（按治本程度排序）

### 方向 1：残缺缓存复用（治本）

让代理能 serve 部分缓存：

- 请求起点落在 `.part` 范围内 → 先吐本地前缀
- 再从断点向上游请求剩余部分并**续写** `.part`
- 写入判定从「只能 `actualStart == cachedBytes`」放宽为「允许从 `cachedBytes` 续写」
- 需处理：`.part` 末尾与上游 Range 的衔接、并发请求、完整性校验

### 方向 2：避免 seek 到缓存外

- 续播位置钳制到已缓存范围（牺牲精确续播体验）
- 或后台补齐缓存到覆盖 `positionMs` 后再起播

### 方向 3：上游连接复用（缓解）

- 去掉代理响应固定 `Connection: close`（:198, :261）
- 改 keep-alive，减少 `Connection reset` 重连开销
- 注意：代理当前是「每请求一连接」模型，改 keep-alive 需处理连接生命周期

### 方向 4：AI 模块的对照实现（可参考）

`AiAsrCoordinator.resolveAudioFile`（:94-104）已按「本地文件 > 完整缓存 > 足够大的 `.part`」直接取本地文件：

```kotlin
if (local != null && local.isFile && local.length() > 0L) return local
if (complete != null && complete.isFile && complete.length() > 0L) return complete
if (part != null && part.isFile && part.length() >= minPartBytes) return part
```

播放器链路没有跟上这个思路，可作为方向 1 的设计参考。

## 6. 相关文件索引

| 文件 | 关注点 |
|---|---|
| `player/AudioController.kt` | `startCurrent`(:640-740)、`resume`(:368-400)、`restoreSession`(:248-265)、`onPrepared`(:758-789) |
| `data/audio/LocalAudioProxy.kt` | `localUrlFor`(:109-114)、`handleClientInner`(:128-177)、`streamFromUpstream`(:211-353)、顺序写判定(:271-278) |
| `data/audio/AudioCacheStore.kt` | `idFor`(:379-385)、`completeFile/partFile/cachedBytes`(:62-83)、`appendPart`(:106-122)、`finalizeIfComplete`(:132-158) |
| `data/audio/TrackCacheLedger.kt` | 单曲上限记账 |
| `data/audio/ByteRange.kt` | Range 解析（不支持末尾式 / 多重区间） |
| `data/prefs/PlaybackSessionStore.kt` | 会话快照（版本 2） |
| `data/download/DownloadSources.kt` | 已下载文件解析 |
| `data/ai/AiAsrCoordinator.kt` | `resolveAudioFile` 对照实现 |
| `MainActivity.kt` | `onStop` 保存会话(:225-229) |
