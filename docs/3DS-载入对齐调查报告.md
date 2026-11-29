# 3DS 载入「初始化编排」对齐调查报告

调查对象：`E:\Refs\azahar\src\android\app\src\main\jni\native.cpp` 的 `RunCitra()`（官方安卓前端）、
`src\citra_libretro\citra_libretro.cpp`（libretro 前端，headless 里的最简参考）、
`src\android\app\src\main\jni\config.cpp`（设置加载），对照我们的 `src\dualpane_agent\jni_3ds.cpp`。

结论先说：**我们不是「少写了一个函数」，而是整体跳过了前端初始化编排里的「设置 + 前端注册」两层。**
载入链路本身的写法（`GetLoader` → `Sys().Load`）是对的，所以问题不是路线错，是编排缺了两段。

---

## 1. 官方的载入序列（RunCitra，native.cpp:237-437）

```
FileUtil::SetCurrentRomPath(filepath)
auto app_loader = Loader::GetLoader(filepath)
app_loader->ReadProgramId(program_id)
system.RegisterAppLoaderEarly(app_loader)      ← 把 loader 先交给内核
Config game_config(program_id)                 ← 读 config.ini / default_ini.h，全量灌 Settings
system.ApplySettings()
Settings::LogSettings()
[建 EmuWindow_Android_OpenGL（主屏 + 副屏，共享 EGLContext）]
Camera::RegisterFactory("image", StillImage::Factory)
Camera::RegisterFactory("ndk", NDKFactory)
Frontend::RegisterDefaultApplets(system)       ← DefaultKeyboard + DefaultMiiSelector
system.RegisterMiiSelector(AndroidMiiSelector)
system.RegisterSoftwareKeyboard(AndroidKeyboard)
system.RegisterMicPermissionCheck(&CheckMicPermission)
Pica::g_debug_context（默认关）
InputManager::Init()
system.Load(*window, filepath, secondary_window.get())    ← 真正的载入
── Load 成功后 ──
system.GPU().ApplyPerProgramSettings(program_id)
Rasterizer()->LoadDefaultDiskResources()
present_thread = jthread(PresentLoop)
system.RegisterCoreLoopThreadId()
while (!stop_run) system.RunLoop()
```

libretro 侧（`retro_init` / `retro_load_game`）更精简，只做了三件事：

```
for (const auto& m : Service::service_module_map)
    Settings::values.lle_modules.emplace(m.name, false);   ← 41 个模块全填 false
Frontend::RegisterDefaultApplets(Core::System::GetInstance());
Core::System::GetInstance().RegisterImageInterface(make_shared<Frontend::ImageInterface>());
... loader->LoadKernelMemoryMode() → RegisterAppLoaderEarly(loader) → system.Load(...)
```

这两条路径能推出「最小可用集」：**设置表填满 + 前端 applet 注册 + early loader + 图像接口**。
相机工厂是安卓特有的可选件。

## 2. 我们现在的做法（jni_3ds.cpp）

```
ApplySaveDir(save_dir)            → FileUtil::SetUserPath + 建 SDMC/NAND/SysData 目录
EnsureLogAndSettings()            → Log 初始化 + 手写 6~7 个 Settings::values 字段
  （resolution_factor / texture_filter / antialiasing / graphics_api / use_cpu_jit / input profile）
ProbeCIA / PrecheckImage          → 自建探针
loader_path 加 "!"
HW::AES::InitKeys(true)
Sys().Load(*g_window, loader_path)    ← 直接进内核，中间少了官方那一整段
```

所以「`unordered_map::at: key not found`」不是意外，是**编排缺席的必然产物**：官方在 `Config` 里把 41 个模块名灌进 `lle_modules`，我们从没做过。

## 3. 缺失清单（按"是否卡载入 / 是否卡运行"排序）

| # | 缺什么 | 官方位置 | 影响 | 代价 |
|---|---|---|---|---|
| 1 | `lle_modules` 表填充（41 项，缺省 false） | libretro:79-81、config.cpp:370-376 | **已实测卡死载入**（0.1.32 修） | 一行循环 |
| 2 | 设置全量默认（`Config` / `default_ini.h`，约 200 项） | config.cpp `Config(u64)` + `Reload()` | 目前只露出一个坑，后续任何依赖 ini 默认的 map/字符串都可能再踩 | 大：要编入 config.cpp + default_ini.h + INIReader；或手写关键 10 项 |
| 3 | `Service::Init` 里各模块的系统存档/网络前置 | 由 `Config` 与前端共同保证 | CECD 就是死在系统存档打不开 | 已在 0.1.34 改为「不 trap + 跳过注册」 |
| 4 | `Frontend::RegisterDefaultApplets(system)` | native.cpp:352、libretro:84 | 游戏调 Mii 选择 / 软键盘（APT applet）时空指针 | 一行，纯 core 实现 |
| 5 | `system.RegisterAppLoaderEarly(app_loader)` | native.cpp:297、libretro:562 | 少 per-game 配置与 early 信息；`Init` 里 `app_loader->DoingInitialSetup()` 走的是 core 自建 loader | 一行（需先自己 GetLoader + ReadProgramId） |
| 6 | `FileUtil::SetCurrentRomPath(filepath)` | native.cpp:293 | per-game 目录 / 存档路径按 rom 归置 | 一行 |
| 7 | `system.RegisterCoreLoopThreadId()` | native.cpp:399、libretro:285 | 不少服务断言「当前线程是 core loop 线程」，未注册时会在运行期 trap（我们现在只到 Init，还没暴露） | 一行，需放在真正跑帧的那个线程里 |
| 8 | `GPU().ApplyPerProgramSettings(program_id)` | native.cpp:385 | Load 成功后按游戏调 GPU 参数 | 一行，Load 通过后再加 |
| 9 | `Rasterizer()->LoadDefaultDiskResources()` | native.cpp:388 | 磁盘着色器缓存预载 | 一行，可选 |
| 10 | Camera 工厂 `image`/`ndk` | native.cpp:345-349 | 游戏开摄像头时无 factory | 高：安卓版是 JNI 到 Java 的 `camera/ndk_camera.cpp`，我们要么自己写桩，要么接受「不支持摄像头」 |
| 11 | Mic 权限检查 / 硬件传感器 / 输入管理器 | native.cpp:356-366 | 与我们自建触摸/按键覆盖重复，可跳 | 跳 |

## 4. 确认不是缺口（有意的差异，别再往这上面找）

- **线程模型**：官方是「emulation 线程 + PresentLoop 独立线程 + surface mutex」，我们是 Java 侧逐帧 `nativeRunFrame` + 自己推流。这套是为副屏推流量身做的，不是缺陷；只要补上 `RegisterCoreLoopThreadId`。
- **surface 生命周期**：官方用 `WaitForEmulationSurfaces` 等 ANativeWindow；我们用 EGL pbuffer 离屏渲染，本来就没有 surface 竞态。
- **Vulkan / 自定义驱动**：已定不启动。
- **`Pica::g_debug_context`**：默认关，跳过。

## 5. 下一步（0.1.35 建议改动，按收益排序）

第一档（便宜、且能一次消掉"设置空表 + 前端空指针"两类坑）：

1. `EnsureLogAndSettings()` 里：遍历 `Service::service_module_map` 把 41 项 `lle_modules` 全填 false（与 libretro 完全一致；即使我们已把 `.at()` 改成 `find`，两层保险都要）。
2. 同上，把手写的 6~7 项扩到「载入必需」的一小组：`enable_required_online_lle_modules=false`、`use_disk_shader_cache=false`、`custom_textures=false`、`lle_modules` 表、`graphics_api`、`resolution_factor`、`texture_filter`、`use_cpu_jit`、`is_new_3ds`（按硬件判断，我们目前固定为 New? 需确认）。
3. `FileUtil::SetCurrentRomPath(path)`，放在 `PrecheckImage` 之前。
4. `Frontend::RegisterDefaultApplets(Sys())`，放在建窗口之前。
5. 用官方写法先建 loader 再 `RegisterAppLoaderEarly`（现在我们靠 core 内部重建 loader，能走但 early 信息缺失）。

第二档（等 Load 过了再加）：`RegisterCoreLoopThreadId`、`GPU().ApplyPerProgramSettings`、`LoadDefaultDiskResources`。

第三档（可选 / 有代价）：摄像头工厂。建议先明确「摄像头不支持」并在菜单里灰掉，别在载入阶段引入 JNI 依赖。

第四档（要做"真对齐"才做）：把 `android/app/src/main/jni/config.cpp` + `default_ini.h` 编进 `libdualpane3ds.so`，用官方 `Config(program_id) + ApplySettings()` 取代所有手写设置。这是根治，但会引入 INIReader 和一堆文件；建议先用第一档把载入跑通，再决定要不要上。
