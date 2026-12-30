# ForkWorld 独立结构寻址

适用 Linux、systemd、Java 25、NeoForge 26.3.0.119。面板与原版命令共用一个本机 Unix 套接字。默认关闭，适用于同一主机上的一个实例。此模板的运行目录仅 root 和独立服务用户可访问，其他服务账户须先配置专用组和目录权限。

## 安装与回滚

- 将相同构建的 ForkWorld JAR 安装在游戏服 mods 和 /opt/forkworld-locator/worker.jar。将 worker.sh 以 LF 换行放到后者同目录，检查脚本列出的世界生成模组及其依赖。配置和非内置数据包不会自动复制。
- 将 forkworld-locator.service.in 中的 @INSTANCE@ 替换为游戏实例绝对路径，保存为 /etc/systemd/system/forkworld-locator.service。实例需要已接受的 eula.txt 和现有 world/data/minecraft/world_gen_settings.dat。启动前检查 /run 位于临时文件系统且容量充足。
- 运行 systemctl daemon-reload 和 systemctl enable --now forkworld-locator。确认 /run/forkworld-locator/query.sock 就绪，随后在游戏服工作目录创建空文件 forkworld/locator.enabled，重启游戏服。此标记在加载时读取。无需客户端升级。
- 游戏中使用原命令 /locate structure，可用结构 ID 或标签。Web 地图 → 结构寻址 → 独立寻址，可直接选择不同维度。起点使用该维度的方块坐标。结果是同种子推算的结构中心和高度范围，不能保证最近、存档中仍存在或可安全传送。
- 模组或种子变化后，重新核对 worker.sh 并重启独立服务。服务未就绪时不会回退到同步查找。回滚时停游戏服，移走启用文件，恢复原 JAR，重启游戏服，运行 systemctl disable --now forkworld-locator。
- 排查可用 systemctl status forkworld-locator 和 journalctl -u forkworld-locator。进程没有外部网络，账号服务和更新检查可能报无法联网。正式服与独立服的日志分开。

## 边界

运行目录、模拟存档和日志位于 /run，私有网络不开放游戏端口。CPU 配额 1.5 核，内存上限 5 GiB。一次只受理一项，缓存最近写入的 256 个成功请求。常规随机散布按 32 圈、同心圆按原版环坐标、自定义放置按附近网格搜索。部分固定地形会用距离场坐标优先验证。最多检查 4096 个候选，约 18 秒后停止继续枚举。单次模组调用如果卡死，独立进程尝试退出，由其自身的看门狗和 systemd 负责恢复。调用端约 26 秒超时。

只接管 Brigadier 的 locate structure 执行器。其他模组绕过命令直接调用世界生成 API、locate biome 和 locate poi 不在范围内。命令仍使用原版权限，异步回复，不能用命令返回值获取距离。
