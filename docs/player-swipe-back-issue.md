# 播放器跟手下滑返回：页面现状与实现交接

> 脱敏交接文档。供接手 agent 实现「播放器页跟手下滑返回」用。
> 所有真实域名、作品 ID、路径以占位符替代。

## 1. 背景

播放器的返回行为**经历了一次明确的需求反转**，接手前务必先理解这段历史，避免改回去：

| 阶段 | 行为 | 状态 |
|---|---|---|
| 早期 | 播放器展开时注册 `PredictiveBackHandler`，手指下滑时覆盖层跟手向下移动，松手位移 ≥12% 则收起，否则弹回 | **已被用户明确要求删除** |
| 当前（main） | 播放器展开时注册一次性 `BackHandler`，点击返回直接收起，无跟手动画 | 现状 |
| 本次目标 | **重新实现跟手下滑返回**，但要吸收早期版本的教训（见 §4） | 待实现 |

用户原话（早期删除时）：「播放页的下滑返回逻辑删了吧，你做的太差了」。
所以本次不是简单恢复旧代码，而是**重新设计实现**。

## 2. 当前页面结构（关键）

播放器是**覆盖层（overlay）**，不是返回栈里的页面：

- 它由 `MainActivity.MainApp` 里的 `playerOverlayVisible` / `playerBackHandling` 控制
- 展开时**不占返回栈**，所以 `NavHost` 的 `popBackStack()` 管不到它
- 关闭走 `closePlayerOverlay()`：先把 `playerBackHandling = false`（立即交还返回处理），再播收起动画
- 覆盖层位置由 `overlayProgress`（`Animatable<Float>`）驱动：1f = 展开，0f = 收起

相关文件：

| 文件 | 作用 |
|---|---|
| `code/MainActivity.kt` | 返回策略集中分发处（`MainApp` 末尾），`playerBackHandling` / `overlayProgress` / `closePlayerOverlay()` |
| `code/ui/component/DampedDragAnimation.kt` | 从 Backdrop 示例移植的阻尼拖拽动画组件（spring damping 1f / stiffness 1000f），可复用 |
| `code/ui/component/TabPager.kt` | 底栏 Tab 的分页承载 |
| `code/ui/component/TabSwipe.kt` | 横滑切页状态 |
| `code/ui/navigation/AppNavigation.kt` | 路由表 `Routes` |
| `PlayerBackGuardTest.kt` | 「播放器返回是一次性的不带跟手下滑」守卫（**需同步改写**） |
| `GlobalBackGuardTest.kt` | 全局返回守卫（**需同步改写**） |
| `PageTransitionGuardTest.kt` | 页面转场守卫 |

## 3. 当前返回策略（MainActivity 末尾，四个分支）

按优先级从高到低：

1. **文本查看器打开** → `BackHandler` 关闭它（一次性，无跟手）
2. **从播放器右上角进入的作品详情** → pop 详情 + 重新展开播放器
3. **顶层页（首页/收藏/设置）tab 间返回** → 注册 `BackHandler`；首页栈非空时注册**空操作**吞掉返回，栈空时**不注册**，让 Android 14+ 系统预测返回接管（保留跟手回桌面）
4. **播放器展开** → 一次性 `BackHandler` 收起 ← **本次要改成跟手**
5. **二级页** → 不注册，交给 NavHost 内置预测返回横滑 pop

关键注释原文：
```
//  2. 播放器展开：一次性 BackHandler 收起播放器（用户明确要求删掉跟手下滑返回）。
```
以及策略 ③ 的注释：
```
// ③ 播放器展开：一次性收起（用户明确要求删掉跟手下滑返回）。
```

## 4. 早期实现的问题（务必避免重蹈覆辙）

早期被删掉的实现大致是：

```kotlin
PredictiveBackHandler(enabled = playerBackHandling && textViewerFile == null) { progress ->
    val start = overlayProgress.value
    var committed = false
    try {
        progress.collect { event ->
            val p = event.progress.coerceIn(0f, 1f)
            if (p >= PLAYER_BACK_COMMIT_PROGRESS) committed = true
            overlayProgress.snapTo(start * (1f - p))
        }
    } finally {
        if (committed) closePlayerOverlay()
        else overlayScope.launch { overlayProgress.animateTo(1f, spring(...)) }
    }
}
```

用户评价「做的太差了」。推测的问题点（接手时请逐条验证并解决）：

1. **提交阈值双重门槛**：`overlayProgress < 0.5f` 判定 + 系统 `event.progress >= 0.12` 提交，两个阈值叠加，导致「要滑出很大范围才确认返回」
2. **只在 system-back 手势下生效**：`PredictiveBackHandler` 只响应系统返回手势，玩家在播放页**直接手指下滑**通常不会触发它（或行为不一致），体验割裂
3. **与列表滚动冲突**：播放页内有可滚动内容（歌词、文件树、推荐），下滑手势容易被误判成返回
4. **动画生硬**：`spring(damping=1f, stiffness=380f)` 回弹，跟手阻尼不匹配
5. **与覆盖层收起动画打架**：`finally` 里直接 `snapTo` / `animateTo`，和 `closePlayerOverlay()` 自己的动画流程并行

## 5. 实现要求（建议）

### 5.1 交互语义

- 在播放器展开、且**手势起点在页面顶部区域**（如顶部 25% 或专属拖拽把手）时才接管下滑
- 手指下滑 → 覆盖层按**阻尼曲线**跟手向下移动（可复用 `DampedDragAnimation`）
- 松手时按 **位移 + 速度** 综合判定：
  - 位移超过阈值（建议 25% 屏高）**或** 下甩速度足够 → 收起
  - 否则弹回展开
- 系统返回键（实体/导航条）仍走一次性 `BackHandler`，不跟手（避免双重处理）

### 5.2 状态与动画

- 用`MutatorMutex` 之类的机制保证跟手动画与收起动画互斥，不要并行
- `overlayProgress` 是唯一事实来源；收起开始时立即 `playerBackHandling = false`（与现有 `closePlayerOverlay()` 一致）
- 淡出/淡入期间（如有）不要接管手势

### 5.3 冲突规避

- 播放页内列表滚动时，手势起点若在列表区域，不接管返回
- 文本查看器打开时，完全不接管（现状策略 ① 优先级最高）
- 从播放页进入的详情页路由（`detailFromPlayerRoute`）生效时，不接管（现状策略 ②）

### 5.4 必须同步更新的守卫测试

- `PlayerBackGuardTest.kt` 的「播放器返回是一次性的不带跟手下滑」→ 改为断言**存在跟手实现**（如 `PredictiveBackHandler` 或有 `pointerInput` 拖拽 + 阻尼动画），同时断言阈值/互斥机制存在
- `GlobalBackGuardTest.kt` 对应断言同步
- 新增测试：验证「列表区域下滑不触发收起」「顶部区域下滑触发」「速度足够时即使位移不足也收起」

## 6. 相关文件索引（docs 仓库 code/ 目录）

| 文件 | 关注点 |
|---|---|
| `code/MainActivity.kt` | 返回策略集中分发、`playerBackHandling` / `overlayProgress` / `closePlayerOverlay()` |
| `code/ui/component/DampedDragAnimation.kt` | 可复用的阻尼拖拽组件 |
| `code/ui/component/TabPager.kt` | 底栏 Tab 分页承载 |
| `code/ui/component/TabSwipe.kt` | 横滑切页状态 |
| `code/ui/navigation/AppNavigation.kt` | 路由表 `Routes` |
| `code/player/AudioController.kt` | 播放器状态（不直接改，但了解 `playbackRequested`） |
| `code/player/PlaybackService.kt` | 前台服务保活 |
| `PlayerBackGuardTest.kt` | 需改写的守卫 |
| `GlobalBackGuardTest.kt` | 需改写的守卫 |
| `PageTransitionGuardTest.kt` | 页面转场守卫 |

## 7. 验收标准

1. 播放器展开时，在顶部区域下滑能**跟手**移动覆盖层，松手按位移/速度判定收起或回弹
2. 在播放页列表区域下滑只滚动列表，不触发返回
3. 系统返回键仍一次性收起播放器，不与跟手逻辑冲突
4. 从播放页进入详情页后返回，仍能正确 pop 详情并恢复播放器（现状策略 ② 不被破坏）
5. 相关守卫测试全部更新并通过
