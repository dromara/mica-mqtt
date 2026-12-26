# 变更记录

## 发行版本

### v2.7.0 - 未发布
- ✨ feat(broker): 新增 mica-mqtt-broker 规则引擎。规则按 `topicFilter`（支持 `+` / `#` 通配）命中消息后，在 action 线程池上顺序执行一组动作（日志、转发到另一台 MQTT、HTTP 回调、重新发布、持久化、告警、webhook），规则支持运行时增删改查与按 topic 匹配调试，动作、匹配器、payload 编解码器、规则来源、规则存储五类扩展点均以 JDK SPI 方式接入。
- ✨ feat(broker): 规则动作在独立线程池 `rule-action-pool` 中执行，t-io 的 IO 线程只负责提交任务，慢后端不再阻塞消息分发；线程池的核心数、最大线程数与队列容量可通过 `MqttClusterConfig` 的 `actionPoolCoreSize` / `actionPoolMaxSize` / `actionPoolQueueSize` 调整。
- ✨ feat(broker): 规则支持 `timeoutMs` 超时控制（默认 5 秒，小于等于 0 表示不限时），超时后中断当前动作并跳过该规则剩余动作，同时记一次失败指标，不影响其它规则的执行。
- ✨ feat(broker): 规则支持用 `codecType` 指定 payload 解码器（`raw` / `string` / `json`），解码结果缓存到规则上下文供匹配器与动作共享，每条消息每条规则只解码一次；内置匹配器补齐 `header` / `jsonPath` / `compound` 三种声明式写法，并可直接用 `Rule#when(expr)` 书写 AviatorScript 条件表达式。
- ✨ feat(broker): 条件表达式升级到 AviatorScript 5.9.0，沙箱模式下注册 `header()` / `contains()` / `now()` / `env()` 函数，求值环境补充 `ts` 变量；表达式编译结果走 LRU 缓存，编译失败在规则挂载期即暴露。
- ✨ feat(broker): 新增 JSON / YAML 规则文件加载器，支持按文件修改时间热加载；规则存储新增变更监听接口，外部（配置中心等）改动存储后本地自动同步挂载与摘除，无需重启 broker。
- ✨ feat(broker): `MqttAction` 按连接键复用 MQTT 客户端连接（默认由 `host:port + clientId + username` 组成，可用 `connectionName` 显式覆盖，避免同 host 不同账号串号），连接在 broker 关闭时统一释放；`store` 模板新增 `file` 存储后端与 `maxAge` 过期策略，`publish` 模板新增 `retainOriginal` 沿用原消息的 qos 与 retain 标记。
- ✨ feat(broker): SPI 加载结果静态缓存，broker 多次构建不再重复扫描服务文件；新增告警通知器 SPI，告警中心自动注册用户提供的钉钉 / Slack / PagerDuty 等通道，用户实现一个工厂类即可对接。
- ✨ feat(client、server): QoS1/2 消息的重传次数与重传间隔可配置（`publishRetryCount` / `publishRetryIntervalSecs`，默认 5 次 / 10 秒），此前固定写死为 5 次 / 10 秒，弱网下的重传窗口只有约 50 秒；Spring Boot 与 Solon 的服务端、客户端插件均已透传对应配置项。重传次数耗尽不代表消息被丢弃，消息仍保留在会话里，重连时补发。
- ✨ feat(starter): Solon 服务端插件补齐持久会话与重传相关配置项（`enablePersistentSession` / `maxOfflineQueueSize` / `offlineMessageTtlSeconds` / `mqueueStoreQos0` / `sessionExpiryIntervalSeconds` / `v311IdleSessionTimeoutSeconds` / `maxInflightPerSession` / `publishRetryCount` / `publishRetryIntervalSecs`），此前只有 Spring Boot 插件支持这些配置。
- ✨ feat(server): 新增 `maxPublishBacklogSize` 配置项（默认 1000），控制单客户端在线待发送队列的条数上限；超过上限的投递会被明确拒绝并打日志，设为 0 或负数表示不限制。
- 🐛 fix(broker): 集群模式下 `MqttClusterBrokerCreator#build()` 改为抛出 `IllegalStateException`。此前 `build()` 只装配集群装饰器、不建立集群连接，调用方若接着调 `MqttServer#start()`，节点会静默退化成单机——集群端口不监听、无节点发现、跨节点消息全部不投递且不报任何错。集群模式请统一改用 `start()`。
- 🐛 fix(broker): 关闭 MQTT 服务端时同步停止集群管理器。此前关闭钩子没有停集群，集群端口不释放（同端口重启绑不上），心跳继续广播使对端无法判死本节点，集群里残留僵尸节点且其 client→node 映射仍被路由命中；现在停止时先广播 `NODE_LEAVE`，再释放集群端口。
- 🐛 fix(broker): `MqttClusterBrokerCreator#build()` 与 `start()` 改为幂等，重复调用返回同一实例。此前重复 `build()` 会重复注册流水线处理器，导致上行报文被处理两遍、本地订阅者收两遍、规则引擎每条消息触发两遍。
- 🐛 fix(broker): 修复规则配置解析器 javadoc 中的非法闭合标签，`mvn package -P release` 此前因该错误无法生成发布产物。
- 🐛 fix(broker): 集群模式下持久会话的离线消息不再丢失。此前集群会话管理器没有接管离线消息方法，入队恒失败、队列长度恒为 0，QoS1/2 的离线消息被静默丢弃且不报错；现在持久会话的离线投递与单机模式行为一致。
- 🐛 fix(broker): 规则模板不再被消息内容注入表达式。此前模板先替换 `{topic}` 等占位符、再求值 `${...}`，发布者只要把表达式写进 topic 就能让 broker 代为求值；现在先求值表达式再替换占位符，替换进来的消息内容不会再被当作表达式扫描。
- 🐛 fix(broker): 表达式环境里的规则对象不再暴露动作属性，`rule` 只提供 id / name / topicFilter，规则动作里配置的 MQTT 账号与 webhook 凭据无法再被表达式读到。
- 🐛 fix(broker): 集群归属登记改为单表维护。此前「远程表 + 本地集合」两张表要成对更新，中间可能同时命中（本地客户端被误判成远程，消息被转发到别的节点）或同时落空（短暂路由盲区）。
- 🐛 fix(broker): 状态同步不再覆盖本节点的本地归属。滞后的同步此前会把本节点正连着的客户端改判成远程，并删掉它的本地持久会话记录。
- 🐛 fix(broker): 跨节点转发的消息与本节点发布遵循同一套语义。此前集群转发绕过了 No Local 判定与 MQTT 5.0 属性重写（有效期不递减、Topic Alias 不剥离），离线订阅者的消息也被直接丢弃；现在跨节点转发同样遵循 No Local、重写属性并把离线消息放入持久会话的离线队列。
- 🐛 fix(broker): 节点离场后的遗嘱发布改为「取遗嘱 → 发布 → 清除」在同一任务内完成。发布失败不再把遗嘱留在库里被后续离场事件重复发布。
- 🐛 fix(broker): 规则删除或更新后，`mqtt` 动作持有的共享连接按引用计数释放，最后一个引用者离开时才断开，不再一直占着连接。
- 🐛 fix(broker): 关闭规则引擎时同步停止文件规则加载器的热加载轮询；规则事件监听器抛异常时日志带上规则 id。
- 🐛 fix(broker): `store` 模板指定的存储类型未注册时，回退到内存实现会打印告警，不再静默地把数据写进内存。
- 🐛 fix(broker): `webhook` 动作对 4xx 响应不再重试（请求本身不合法，重试只会持续打爆对端），可重试的失败之间加入退避。
- 🐛 fix(broker): 存储层补上参数与数据校验：清理周期非法时在装配阶段就报错，不再拖到启动时才炸；retained 消息长度先校验再分配，损坏数据不再触发超大数组分配。
- 🐛 fix(broker): H2 在途消息按 clientId 精确匹配。此前按存储键前缀扫描，clientId 形如 `dev:1` 时它的 QoS 1/2 在途消息会被算到 `dev` 名下，跨客户端串号；现在按整段 clientId 比对。
- 🐛 fix(broker): 集群会话管理器接管持久标志。此前 `bindSession` 未被覆写，接口默认实现会丢掉持久标志，协议判定的持久会话在集群节点上退化为非持久会话；现在显式转调并同步持久化。
- 🐛 fix(server): 修复规则树漏配 `+` 后接 `#` 的 topicFilter（如 `a/+/#`、`+/#`）——此前以 `+` 结尾的层级不再收集其 `#` 子节点，`#` 匹配零个层级时规则静默不触发；现在规则树的判定与订阅树、`TopicUtil.match` 一致。
- 🐛 fix(server): 修复 MQTT 5.0 Subscription Identifier 回带——此前 `searchSubscribe` 只返回享元订阅数据、丢失命中的 topicFilter，导致 PUBLISH 的 `SUBSCRIPTION_IDENTIFIER` 属性始终不回带；现在精确、通配与共享订阅均回填订阅时写入的 id，`clear()` 也同步清理该映射。
- 🐛 fix(server): 修复多条订阅命中同一客户端时的 `retainHandling` 合并——此前只取先合并那条的值，结果随订阅顺序变化；现在恒取各条中更严格的档位，与单条 filter 重复订阅的语义一致。
- 🐛 fix(server): 被拒绝的 QoS 2 发布不再绕过发布鉴权。此前服务端在 PUBREC 拒绝时仍登记在途记录，客户端补发 PUBREL 后消息会被投递给订阅者；现在被拒绝的消息不进在途记录，客户端补发 PUBREL 只会收到 `PUBCOMP PACKET_IDENTIFIER_NOT_FOUND`，消息不会投递。
- 🐛 fix(server): 会话过期与遗嘱延迟真正生效。此前两个调度器只登记任务句柄、不提交给时间轮，会话永不过期、带 Will Delay 的遗嘱永不发送；现在任务提交到运行中的时间轮。
- 🐛 fix(server): Will Delay Interval 从连接断开时开始计时。此前在 CONNECT 时就登记延迟任务，连接存活超过延迟时长后遗嘱会在客户端仍在线时被提前发布；现在断开时才启动延迟任务，取「延迟到期」与「会话结束」中较早者，客户端在延迟窗口内重连会撤销待发任务。
- 🐛 fix(server): 会话保留期限按协议统一计算。MQTT 3.1.1 的 `Clean Session = false` 现在是持久会话（默认空闲上限 0 表示永久保留），断开后不再被当作立即删除；MQTT 5.0 未声明 `Session Expiry Interval` 时按 0 处理（连接关闭后会话即结束，服务端兜底默认值由 7200 秒改为 0，需要时仍可显式配置），显式声明的时长与 `DISCONNECT` 中的更新值照常生效。
- 🐛 fix(server): 同 clientId 互踢时保留旧会话与订阅。此前新连接踢掉旧连接时会连带清掉会话状态，客户端重连后 CONNACK 报 `Session Present = 1` 却收不到任何消息；现在只关闭旧连接，会话与订阅留给新连接继续使用，声明 `Clean Start = true` 时才整体丢弃。
- 🐛 fix(server): 同一来源的发布按顺序投递。此前相邻消息被独立提交给并行执行器，订阅者收到的顺序随线程调度变化；现在按发布来源散列到固定数量的串行槽位，同一来源保序、不同来源互不阻塞。
- 🐛 fix(server): 会话恢复遵守新连接的下行窗口。此前离线队列回放直接取消息、登记并发送，绕过 Receive Maximum 占位，客户端声明上限 1 时会在第一条确认前连收数条；现在旧会话在途记录先解除额度占用，回放与实时投递共用本连接额度，额度不足的记录保留待发状态、等确认释放后按原编号与原阶段续发。
- 🐛 fix(server): 在线积压队列有上限。此前客户端长时间不确认时待发送队列无限增长，慢接收端能把服务端内存撑爆；现在积压条数超过上限后新的投递被明确拒绝并打日志，不再静默堆积。
- 🐛 fix(server): MQTT 5 同一连接不再按定时器重复发 PUBLISH。此前下行重发策略不区分协议版本，MQTT 5 客户端在一条连接上约 10 秒后会收到重复的 PUBLISH；现在 MQTT 5 只保留在途状态、不在当前连接上重发，跨连接恢复交由会话续发处理。
- 🐛 fix(server): 重复订阅同一过滤器时整体覆盖选项。此前新选项与旧值合并，QoS 从 1 改为 0 后实际转发仍是 1；现在同一客户端、同一完整过滤器的订阅直接覆盖为最新选项，不同过滤器同时命中时的聚合规则不变。
- 🐛 fix(server): 下行发布携带本次命中的订阅标识。此前实时转发、保留补发与离线回放构造属性时都没带上标识，客户端收到的 PUBLISH 属性长度为 0；现在三条路径都按本次命中的订阅回带 `SUBSCRIPTION_IDENTIFIER`，未带标识的订阅者不会收到别人的标识。
- 🐛 fix(server): 保留消息按当前订阅与连接重建。此前补发时沿用发布端的 QoS、连接级 Topic Alias 与初始有效期，新订阅的获准值与已过时间都不参与构包；现在按订阅 QoS 裁剪、保留 RETAIN 标志、剥离发布端的别名并按已过时间扣减有效期，过期不再补发。
- 🐛 fix(server): 保留主题前缀解析后携带真实 TTL。此前发布入口解析 `$retain/{ttl}/{topic}` 后只把真实主题传下去，存储环节重复解析得到 0 秒，短保留消息被当成常驻消息；现在有效时长随发布上下文下发，存储环节直接使用。
- ⚡ perf(server): 匹配时直接取得订阅标识。此前每命中一个订阅者都要反查该客户端的全量订阅表，带标识的订阅一多就会退化成全表扫描；现在匹配时一并带出标识，命中集合的遍历次数不再随无关订阅增长。
- 🐛 fix(codec): SUBACK 的拒绝结果按目标协议编码。此前 MQTT 5 的细分失败码被原样写进 3.1.1 的 SUBACK（3.1.1 只允许 0x00/0x01/0x02/0x80）；现在 3.x 的失败统一映射为 0x80，MQTT 5 保留具体原因码，同时修正了原因码收敛比较的符号位问题。
- 🐛 fix(common): 主题分层保留首尾空层级。此前主题 `/` 只切出一层，前缀树查询与 `TopicUtil.match` 给出相反的匹配结果；现在首尾与连续分隔符产生的空层级都作为独立一层保留，两处匹配结论一致。
- 🐛 fix(broker): 集群接管会话时不再把新建会话当成恢复会话。此前新节点接管后会把旧节点的在途消息与订阅副本搬过来，已丢弃的会话被续传；现在以 `Clean Start` 作为新建/恢复判据，新建会话直接丢弃旧副本。
- 🐛 fix(broker): 合并迟到的状态快照时保护本节点归属。此前 `syncFullState` 的形参遮蔽了字段，保护条件读到对方的快照，本节点正连着的客户端会被改判成远程；现在入参改名并按本节点的归属表判断。
- 🐛 fix(client): 修复握手超时用例的偶发失败。用例里的服务端在回完 CONNACK 后立即断开连接，与 `isConnected()` 的断言形成竞态，表现为 CI 上时红时绿；现在服务端回完 CONNACK 继续持有连接，断言不再依赖竞态。
- 🐛 fix(client): 客户端断线重连后补发未确认的 QoS1/2 消息。此前已发出但未收到 PUBACK / PUBCOMP 的消息只留在客户端 session 里，重连时既不补发也不清理，等于静默丢失；现在重连后自动补发，已收到 PUBREC 的补发 PUBREL，其余补发置 DUP=1 的 PUBLISH 且 packetId 保持不变。
- 🐛 fix(server): 消息被丢弃时输出 WARN 日志。此前订阅端离线且会话非持久时，离线消息被丢弃只留一条 debug 日志，离线队列与在途窗口溢出丢最旧时更是没有任何提示，问题排查无从下手；现在这三处都会打出带 clientId / topic 的 WARN 日志，并说明如何开启持久会话。
- 🐛 fix(client): 按 PUBREC 原因码决定是否进入 PUBREL。此前客户端无条件进入 PUBREL 并直接复用 PUBREC 的可变头，失败原因码与仅适用于 PUBREC 的成功码被一起复制进 PUBREL；现在按无符号原因码判断，失败时停止计时、清在途并归还额度，成功时只沿用包号构造合法的 PUBREL，收到 PUBCOMP 后才完成。
- 🐛 fix(client): 服从 CONNACK 声明的上行接收上限（Receive Maximum）。此前客户端不建立服务端接收额度，第一条高 QoS 消息未确认时就能发出第二条；现在每次连接按 CONNACK 初始化额度，直接发布、待发冲刷与会话恢复续传统一占位，满额排队或拒绝，PUBACK/PUBCOMP/失败 PUBREC 各只释放一次。
- 🐛 fix(client): 恢复会话时续传未完成的发布。此前 CONNACK 后只补订阅并冲刷未发队列，遗漏已发出未确认的在途表，持久会话重连后旧包不再出现；现在 Session Present=1 时按原包号与 QoS 阶段续发带 DUP 的 PUBLISH 或对应 PUBREL，新会话则结束旧交换。
- 🐛 fix(client): 主动断开后无参 `reconnect()` 能重新拨号。此前无参重连只查找仍活跃的旧上下文，断开后拿到 null 即返回，业务明确要求重连却无新连接；现在复用最近一次的连接上下文发起重连，与自动重连共用同一目标，从未连接过时按保存的目标直接拨号。
- 🐛 fix(client): 补订阅确认前允许取消订阅。此前重连补订阅把只读列表交给待确认状态，取消调用 `removeIf` 抛 `UnsupportedOperationException`；现在待确认记录持有可更新副本并标记取消，保留原请求顺序以对齐 SUBACK 原因码，已取消项不会被迟到 SUBACK 复活。
- 🐛 fix(broker): 集群会话装饰器转发有状态操作。此前积压增取、计数、清理、在途枚举与 QoS2 阶段读写走接口默认空操作，调用方以为已接纳而实际队列为空；现在显式委托这些操作，接纳失败返回真实结果。
- 🐛 fix(broker): 默认消息存储也接入集群复制。此前集群只包装已存在的消息存储，默认的内存实现到服务端构建时才创建，默认组的保留消息与遗嘱只留在本节点；现在统一在创建器入口取得并包装同一份存储，单机行为不变。
- 🐛 fix(broker): 服务端 `publishAll` 进入发布管线，普通订阅与共享订阅都走集群选路。此前 `publishAll` 只查本地普通订阅，客户端在其它节点订阅或加入共享组时服务端发布无人收到；现在服务端发起的发布带来源标记进入管线，由集群选路转发，本地订阅仍按原语义投递，retain 与消息监听器不重复触发。
- 🐛 fix(broker): 节点重新发现后补拉订阅路由。此前只要历史收到过一次全量状态，节点离场再重新发现就会跳过同步，该节点的订阅路由无法恢复、跨节点消息漏投；现在按节点与本次重新加入判断是否需要同步，合并并发拉取，收到成功结果后结束该轮且不清除其它节点状态。
- 🐛 fix(broker): 设备迁移时被顶替的旧连接不再发布遗嘱，避免新连接在线时误报设备下线。
- 🐛 fix(broker): 规则加载器在引擎启动后也能真正加载并监听。此前 `start()` 幂等开关挡住启动后追加的加载器，loadAll 与 setListener 次数都是 0；现在按加载器实例记录安装状态，启动后新增的加载器立即安装一次，重复 add 与重复 start 都不重复监听，加载失败可重试。创建器新增启动前配置入口 `addRuleLoader`。
- 🐛 fix(broker): 规则动作池饱和时显式拒绝并在失败指标中上报规则 ID，不再用 CallerRunsPolicy 在提交线程（t-io IO 线程）执行慢动作导致超时看门狗来不及介入。
- 🐛 fix(broker): 规则更新失败时保留上一版可运行规则。此前先保存新版本、引擎先摘旧监听再物化动作，安装失败被当成通知异常吞掉，更新仍返回成功但实际命中数由 1 变 0；现在写入前先按新配置物化 matcher 与 action，失败即抛错且不改存储、不派发事件，引擎侧物化失败也保留旧监听。
- 🐛 fix(server): DISCONNECT 原因码 0x04（Disconnect with Will Message）现在进入遗嘱流程。此前只有 0x00 之外的断开都被标为正常退出，关闭监听因而跳过遗嘱，零延迟场景下订阅端收不到遗嘱；现在仅 0x00 取消并清理遗嘱，其余原因码保持非正常断开标记。
- 🐛 fix(server): Keep Alive 与全局周期相等时仍按连接计算。此前协商值恰好等于全局默认值（120 秒）会跳过单连接覆盖而走全局系数判断，可能提前断开；现在正的协商值（含服务端 Server Keep Alive 覆盖）一律按连接写入原始时长，全局配置语义不变。
- 🐛 fix(server): 停止服务端时释放自建资源。会话过期与遗嘱延迟任务先取消，自建的时间轮在最后一个使用者退出后关闭（外部传入的共享实例不关）；多协议启动中途失败时逆序停止已启动的监听器并释放资源，避免端口仍可连上的半启动状态。
- 🐛 fix(server): t-io 配置改用 Creator 持有的线程池。此前 `TioServerConfig` 用默认构造自建池，Creator 的 tioExecutor/groupExecutor 闲置且无人关闭，停止后残留线程；现在把配置的池传给真正的使用方。
- 📝 docs: 升级指南补充认证处理器 `IMqttServerAuthHandler#authenticate` 返回类型由 `boolean` 改为 `MqttConnectReasonCode` 的二进制不兼容说明与重编译要求。
- 🐛 fix(build): JDK 21 及以上显式开启注解处理。JDK 23 之后 javac 不再隐式执行 classpath 上的注解处理器，Lombok 与 mica-auto 静默失效，starter 模块编译时 getter、log、构造器全部报找不到符号；现在按 JDK 版本启用 `-proc:full`（JDK 8 不支持该参数，故不全局开启）。
- ♻️ chore(broker): 补全 `module-info.java` —— 导出 `rule.ext.aviator` / `rule.ext.template` 两个包，声明 aviator 与 caffeine 依赖，snakeyaml 按可选依赖声明。
- ♻️ chore(ci): CI 按 JDK 分支构建 —— Java 8 跳过需要 Java 17+ 的 example 模块，Java 21 编译全部模块（含 example），示例编译失败不再无人察觉；job 名正确显示 JDK 版本；新增集群集成测试步骤，`*IT` 类不再只靠本地手工执行。
- ♻️ chore(deps): dependabot 与 renovate 不再排除 caffeine，该直接依赖恢复自动升级。
- 🧪 test(broker): 新增 Broker 生命周期回归测试，覆盖集群模式入口约束、构建与启动幂等、关闭后集群端口释放；并修正规则引擎共享 sink 用例的断言方式，消除因跨规则执行顺序不确定导致的偶发失败。
- 🧪 test(broker): 新增集群持久会话离线消息回归测试与规则模板注入安全测试，覆盖离线消息入队与回放、topic 内容不被求值、规则凭据不被表达式读取、替换值不被二次扫描。
- 🧪 test(client): 新增客户端补发回归测试，用裸 socket 搭一个不回 PUBACK / PUBCOMP 的极简 broker，覆盖 QoS1 未确认消息重连后补发 PUBLISH（置 DUP=1、packetId 不变）与 QoS2 进入 PUBREL 阶段后重连补发 PUBREL 两条路径；同时补充重传策略与重传耗尽回调的单元测试。
- 🧪 test(server、broker): 新增会话保留期限（MQTT 3.1.1 持久会话、MQTT 5.0 缺省与显式时长）、发布鉴权（被拒绝的 QoS 2 不得投递）、H2 在途消息按 clientId 精确匹配、以及过期任务真正到期的回归用例。
- 🧪 test(client): 新增客户端协议回归测试，覆盖 PUBREC 成功/失败原因码、CONNACK 接收上限、会话恢复续传、主动断开后无参重连、补订阅确认前取消订阅；新增 SUBACK 按版本编码、主题层级、保留消息选项、MQTT5 不重发等回归用例，并更新相关既有测试的期望。
- 🧪 test(broker): 新增规则加载器时机与动作池饱和回归测试，覆盖启动前后 addLoader 各安装一次、重复 add/start 不重复监听、饱和时第三项被拒绝且不在提交线程执行；并补充规则更新为未注册动作时失败回滚、旧规则与事件保持不变的用例。
- 📝 docs(broker): 规则引擎设计稿补充「实现现状与偏差」章节，明确线程池执行模型、存储后端选择与 SPI 位置的调整；`mica-mqtt-broker/README.md` 补充规则引擎用法示例并修正为可直接编译的写法（端口配置、集群配置构造、集群模式入口），集群管理器方法清单按实际 API 重写，测试章节改为列出实际存在的测试类并标注三个 `*IT` 类需显式激活 Maven profile 才能执行。
- 📝 docs(broker): 文档与实现现状对齐 —— `docs/todo/README.md` 收录规则引擎设计稿，补齐阅读顺序、问题索引与版本状态表；`docs/todo/mqtt-server-cluster-tasks.md` 的 21 个任务清单新增状态列，逐项标注完成 / 部分完成 / 未做。
- 📝 docs: 服务端消息处理架构已改为消息管线，README、升级指南中失效的 `AbstractMqttMessageDispatcher`、`ClusterMessageDispatcher` 引用同步为双管线（`IMqttMessagePipeline` / `IMqttPublishPipeline`）与集群 `ClusterPublishHandler` 的实际用法，并补充 2.6.0 迁移章节。

### v2.6.15 - 2026-11-11
- ♻️ chore(build): 显式声明 `maven-surefire-plugin` 3.5.2，避免低版本 Maven（3.8 及更早默认绑定 2.12.4，不支持 JUnit 5）静默跳过单元测试。(github #225) 感谢 @wjpdream 贡献。
- ℹ️ 说明: PR #225 未采纳 —— 服务端互踢下发 `DISCONNECT(0x8E Session taken over)`、客户端被顶号后自动重建 clientId、`uniqueId` 追加来源地址三项均未合入本分支：前者收益依赖客户端配套改造、集群跨节点接管场景也覆盖不到，后两者与「clientId 唯一、为空时由服务端兜底分配」的设计冲突。提交与贡献记录保留在 git 历史中。
- ⬆️ 升级 mica-net 到 2.0.18 gitee #IKTN7P websocket 握手按 RFC 6455 重写，优化 SSL。感谢 @zhanghaiyang 反馈和 @wjpdream 贡献。

### v2.6.14 - 2026-11-05
- ✨ feat(client): 客户端支持解析服务端下发的 `DISCONNECT` 报文（新增 `IMqttClientProcessor#processDisconnect`），按 MQTT 5.0 要求关闭网络连接，并输出断开原因码。(github #226) 感谢 @wjpdream 贡献。
- 🐛 fix(common): 修正 MQTT 多级通配符位置校验，`TopicUtil.match()` 与 `validateTopicFilter()` 共用同一套规则，`sport#` 这类非法过滤器不再被当成 catch-all 放行。(gitee #32) 感谢 @moon_hunter 贡献。
- 🐛 fix(client): 修复等待 CONNACK 期间重复重连、重复打开 Socket 的问题。重连判定由 MQTT 握手态改为 TCP 连接态，并新增 CONNACK 握手超时，超时后关闭连接并触发重连。(github #222) 感谢 @xuewenquan 贡献。
- ✨ feat(client): 新增 `connAckTimeout` 配置项（秒，默认 10），控制等待 MQTT CONNACK 的超时时间，小于等于 0 表示不等待；`timeout` 配置仅控制 TCP 连接超时。
- 🐛 fix(broker): 修复集群跨节点 ClientId 接管时旧连接未关闭、过期下线误清理新连接订阅的问题。(github #223) 感谢 @xuewenquan 贡献。
- 🐛 fix(codec): 修复明文端口收到非 MQTT 流量（如 TLS ClientHello、HTTP 请求）时被误报为 `invalid QoS: 3` 的问题。(github #226) 感谢 @wjpdream 贡献。
- ♻️ 各种 MQTT 原因码枚举补齐中文描述并增强 `toString` 输出，异常与日志更易读。
- ⬆️ 升级 mica-net 到 2.0.17 keepalive 系数 heartbeatBackoff `x2` 逻辑下沉到 mica-net。

### v2.6.13 - 2026-09-27
- ✨ mica-mqtt-client 接口支持 Default Method (github #217) 感谢 @galaxy-sea 贡献。

### v2.6.12 - 2026-09-19
- 🐛 fix(codec、common): 修复重传时 `SUBSCRIBE`、`UNSUBSCRIBE`、`PUBREL`、`PUBREC` 的固定头 DUP 位被错误置 1，发出 `0x8A`、`0xAA` 等非法报文被严格校验的 broker 断开连接。gitee #IKH0V8 感谢 `@mxyyyy` 反馈。
- ♻️ `MqttEncoder` 编码固定头时按报文类型统一判定 DUP（仅 `PUBLISH(qos > 0)` 生效，其他报文 bit3 强制为 0），调用方误置也不会再发出非法报文。
- ✨ `MqttFixedHeader` 新增 `setDup(boolean)` 和 `isDupEffected()`，重传时复用原固定头，不再重新构建。
- 🐛 fix(client): `unSubscribe` 未校验 `getContext()` 判空，断开窗口内调用会 NPE。
- ✅ test(codec、common): 补充编解码回归测试，新增 `MqttEncoderFixedHeaderTest`（各报文类型固定头首字节，覆盖 `DUP`/`QoS`/`retain` 组合）与 `MqttCodecRoundTripTest`（`CONNECT`、`PUBLISH` QoS 0/1/2、`SUBSCRIBE`、`UNSUBSCRIBE`、`PINGREQ` 编解码往返）；`RetryProcessorTest` 改为真实驱动 `RetryProcessor` 断言重传行为。

### v2.6.11 - 2026-09-18
- chore(build): 调整 mica-net 版本为 2.0.16，修复 `ClientReConnTask` 重连时错误判断，调整 `DefaultTimerTaskService` 默认时间轮粒度。

### v2.6.10 - 2026-09-11
- feat(client): MqttClientPublish 主题占位符支持方法参数，新增 @TopicParam 参数注解，配合 resolveTopic(Function) 按需取值。 (gitee #IKED1S) 感谢 @humlzy 反馈。
- fix(mica-mqtt-client): getContext() 校验缓存 context 活体，失效时重新获取。
- docs(readme): 更新 mqtt服务器 MCP 协议 文档 streamable http 和 sse 端点说明。
- chore(deps): 更新 mica-net 到 2.0.15，支持 MCP 协议到 2026-07-28。

### v2.6.9.1 - 2026-08-10
- feat(auth): mica-mqtt-server 优化 HTTP API 认证支持多种方案。
- refactor(cluster): mica-mqtt-broker 优化 H2InflightStore 的异步写入线程池。
- 🐛 升级到 mica-net 2.0.14，修复 v2.0.13 中 `Tio.close` 将 `tryLock` 改为阻塞 `lock` 导致的 TOCTOU 竞态。

### v2.6.9 - 2026-08-05
- ✨ mica-mqtt SSL 支持 TLS 协议版本列表（如 TLSv1.2、TLSv1.3）等配置，简化使用。
- ✨ 添加 Spring Boot、Solon SSL 对 TLS 协议版本等配置项的配置。
- ♻️ mica-mqtt-client 移除内置的 `MqttSSLEngineCustomizer`，改为配置参数驱动。
- ⬆️ 升级到 mica-net 2.0.13

### v2.6.8.3 - 2026-07-23
- 🐛 升级到 mica-net 2.0.12 优化异步 Accept 注册逻辑，提前注册下一次监听以避免连接初始化阻塞后续接入和优化异常后的接入，gitee #IK377S 感谢 `@scafel` 反馈。

### v2.6.8.2 - 2026-07-22
- 🐛 mqtt-codec 修复 UNSUBACK 消息的 MQTT 版本兼容编码 github #201 感谢 `@waterlyx` 反馈。

### v2.6.8.1 - 2026-07-21
- 🐛 mqtt-server 修复 `MqttConnectHandler` 中 `Maximum QoS` 属性处理逻辑，确保符合 MQTT 5.0 规范。github #200 感谢 `@waterlyx` 反馈。

### v2.6.8 - 2026-07-10
- ✨ mqtt-server 支持 MQTT 5.0 服务端能力属性及断开连接扩展配置，包括 Receive Maximum、Maximum QoS、Retain Available、最大报文大小等。
- ✨ mqtt-server 优化 MQTT 5.0 协议支持及消息处理逻辑，支持空 `clientId` 自动分配、QoS1/2 发布被拒发送 ACK、订阅原因码细化等。
- ✨ mqtt 完成 MQTT5 多个报文 Reason Code 及 Server Keep Alive 功能（PUBACK/PUBREC/PUBREL/PUBCOMP/DISCONNECT/SUBACK/UNSUBACK）。
- ♻️ 重构 mqtt-server 消息处理架构，按消息类型拆分 Handler 并抽象基类，统一分发流程。
- ♻️ session 优化 `TrieTopicManager` 订阅管理结构，享元模式复用订阅数据、区分精确订阅与通配订阅，提升内存与发布匹配效率。
- ♻️ mqtt-codec 优化 `StringPair` 与 `BooleanProperty` 相关方法，统一基于 `Objects` 工具类实现。
- 🐛 mqtt 修复高版本 QoS 消息发送逻辑。
- 🐛 mqtt-codec 加强协议解码器校验与错误处理（连接标志位、遗嘱标志、订阅选项保留位等）。
- 🐛 mqtt 修复 `MqttProperty` 的 `hashCode` 和 `equals` 实现，避免空指针异常。
- 🐛 mqtt-codec 修正 `MqttUnSubAckBuilder` 中原因码的处理逻辑，新增 `valueOf(byte)` 优化查找。
- 🐛 mqtt 修正 `WSS监听器` 启用逻辑判断 github #193 感谢 `@laoLiangLoveProgram` 反馈。
- 🔧 修正配置中 `client-auth` 枚举大小写与键名（统一为 NONE），`mcp-server` 键改名为 `mcp`。
- 📝 重构 `mqtt5-features` 文档至 v2.0，完善服务端架构与特性说明。
- 🧪 添加 MQTT 5.0 单字节布尔属性往返测试用例，覆盖 REQUEST_PROBLEM_INFORMATION、RETAIN_AVAILABLE 等属性。
- 🧪 添加客户端重连混沌测试用例（FakeBroker 模拟），覆盖服务端重启与异常握边界。
- 🧪 完善 `InMemoryMqttSessionManager` 单元测试覆盖（含订阅、packetId 分配、QoS/共享订阅、待发送消息等）。
- ⬆️ 升级到 mica-net 2.0.11 正式版，重连问题 #IJVOZ7 再次尝试修复，感谢 `@mydeoschina` 反馈。

### v2.6.7 - 2026-07-01
- 🐛 mqtt-server 优化客户端互踢时的会话清理逻辑，感谢 `@十年` 反馈。
- ⬆️ mica-net 升级到 2.0.8，修复重连后 TcpSendRunnable.writing 未复位，可能导致 MQTT CONNECT 无法发送的问题 (gitee #IJVOZ7)，感谢 `@weibin268` 反馈。

### v2.6.6 - 2026-06-13
- ⬆️ mica-net 升级到 2.0.5 正式版，修复 🐛 SSL + ProxyProtocol 代理协议时编解码异常。gitee #IJT44K 感谢 `@zjwon` 反馈。

### v2.6.5 - 2026-06-07

- feat(mqtt): 新增MqttClientSubscribe注解enabled属性并支持启用过滤 gitee #IJSP5A 感谢 `@tan90` 反馈。
- fix(mqtt-server): 修复消息转发 gitee #IJSJRM 感谢 `@xego` 反馈。
- test(mica-mqtt-server): 添加mqtt server与client集成测试覆盖。

### v2.6.4 - 2026-05-31

- 🐛 mica-mqtt-client-solon-plugin 修复 mqttClientCreator Bean 初始化，gitee #IJPTRT 感谢 `@linziguan` 反馈。
- 🔧 mica-mqtt-client 待发送消息队列默认关闭（pendingPublishQueueEnabled 默认 false），兼容老版本行为。gitee #IJLYLL 感谢 `@wssam` 反馈。
- 🔧 solon-plugin 插件初始化改用 LifecycleBean 接口，提升兼容性（兼容2.8.0+），避免高版本 solon 编译后导致低版本 solon 运行时报错。
- 🔧 mica-mqtt-server-solon-plugin 重构并简化服务器创建逻辑，优化指标绑定方式。

### v2.6.3 - 2026-05-06

- ✨ mica-mqtt-client 支持 MQTT 连接前待发送消息队列（默认10条）机制，连接成功后会自动发送。
- ✨ mica-mqtt-broker 优化节点名称设置逻辑。
- ⬆️ mica-net 升级到 2.0.3 正式版。

### v2.6.2 - 2026-04-12

- ⬆️ mica-net 升级到 2.0.1。
   - 【不兼容】从 `org.tio` 迁移到 `net.dreamlu.mica.net` 避免跟原版 `t-io` 包冲突 gitee #IFY7D6 感谢 `@wssam` 反馈。
   - 支持 PROXY protocol V2 解析功能。

### v2.6.1 - 2026-03-28

1. ✨ 新增了 mica-mqtt-broker 模块，提供 mqtt 原生集群能力（优化完善中，欢迎试用、讨论）。
2. ✨ mqtt-server 增加服务端主动断开 mqtt 连接功能（mqtt5.0）
3. 🐛 修复 2.6.0 版本引入的保留消息发送 bug gitee #IH1HFV 感谢 `tan90` 反馈。
4. ⬆️ mica-net 升级到 1.3.4，mcp 支持 http streamable mcp。

### v2.6.0 - 2026-03-17

- feat(mqtt-server): 支持 MQTT 5.0 订阅的 No Local 标志功能，gitee #IDB1DN 感谢 `@rocker` 反馈。
- feat(mqtt-server): 重构消息处理架构引入消息处理管线，MQTT 5.0 消息转发属性 properties 处理。

### v2.6.0-M1 - 2026-03-01

- feat(mqtt-server): 支持 MQTT 5.0 订阅的 No Local 标志功能，gitee #IDB1DN 感谢 `@rocker` 反馈。
- feat(mqtt-server): 重构消息处理架构引入消息处理管线，消息转发携带 mqtt 5.0 properties 属性。

### v2.5.14 - 2026-11-20
- ⬆️ mica-net 升级到 1.3.8，解决 死连接不释放导致OOM

### v2.5.13 - 2026-07-01
- 🐛 mqtt-server 优化客户端互踢时的会话清理逻辑，感谢 `@十年` 反馈。
- ⬆️ mica-net 升级到 2.0.8，修复重连后 TcpSendRunnable.writing 未复位，可能导致 MQTT CONNECT 无法发送的问题 (gitee #IJVOZ7)，感谢 `@weibin268` 反馈。

### v2.5.12 - 2026-02-10
- ✨ 在 Solon 和 Spring Boot 配置中新增多线程池大小配置，包括 group-executor-size、tio-executor-size、mqtt-executor-size、
  和废弃的 biz-thread-pool-size（统一使用 mqtt-executor-size）
- ✨ 将 mica-mqtt-client 中 groupExecutor 的默认线程数由 2 增加至 4
- ⬆️ 将 mica-net 版本从 1.2.7 升级到 1.2.8，修复 DecodeRunnable 中 lastByteBuffer 未清空，client 可能导致的重连解析问题

### v2.5.11 - 2025-12-28

- ✨ mica-mqtt-common 重构 TopicTemplate 优化匹配和变量提取逻辑，支持除了 `${var}` 变量还带 `+`、`#` 的情况。感谢 `@十年` 反馈。
- ✨ mica-mqtt-common 优化 TopicUtil 保留消息相关逻辑并简化 TopicFilterType。
- ✨ mica-mqtt-common 将 TopicUtil getFieldValue 方法替换为 ClassUtil 的实现，并且支持 Map。
- ✨ mica-mqtt-codec 优化 MQTT 消息解码逻辑，减少中间变量和对象，提升性能。
- ✨ mica-mqtt-codec 优化 MQTT 订阅和取消订阅消息 Topic 编码，避免重复编码，提升性能。

### v2.5.10 - 2025-12-20

- ✨ mica-mqtt-client 支持使用 MqttSubscriptionOption 进行订阅配置 感谢 `@rocker-cheng` 反馈（gitee #IDB1DN）
- ✨ mica-mqtt-codec 优化 MQTT 消息解码代码结构，编解码逻辑，减少不必要的对象创建，提升内存使用效率。
- 🔧 移除不必要的 @org.springframework.lang.NonNull 注解，spring7 已移除。
- 🐛 修复 UnSubAck 消息中的取消订阅原因码应该为单字节。
- ⬆️ 升级到 mica-net 1.2.6，JsonUtil 添加 isValidJson 和 readMap 系列方法。

### v2.5.9 - 2025-11-29

- ✨ mica-mqtt-client solon 和 spring 插件 MQTT 客户端订阅中的 beanName 支持占位符解析，感谢 `@tan90` 反馈（gitee #ID7PF6）
- ✨ mica-mqtt-server ClientInfo 添加 SSL 和 WebSocket 标识。
- ⬆️ 升级到 mica-net 1.2.4，优化 sse，修复 jackson3 方法错误。

### v2.5.7 - 2025-11-07

- ✨ mica-mqtt-server 新增 `/api/v1/stats/sse` 接口，支持通过 SSE 实时获取服务器统计信息
- ✨ example 升级到 solon 3.7.0 更改相关依赖命名规则
- ⬆️ 升级 mica-net 到 1.2.2 支持 snack4 json 序列化，内存优化和消息发送性能优化
- 🐛 mica-mqtt-server-solon-plugin 移除 MqttServerConfiguration bean MqttFunctionManager 的 static 修饰符

### v2.5.6 - 2025-10-27
- 🐛 修复 MQTT 解码器中的缓冲区读取问题，修复解码异常重连后无法恢复的问题。（所有版本）
- ⬆️ 升级 mica-net 到 1.2.1，修改慢包读取 (gitee #ID3IAU)，影响范围（2.5.5）

### v2.5.5 - 2025-10-10
- ✨ mqtt-client 添加通过 `Consumer<MqttWillPublishProperties>` 函数式接口自定义遗嘱属性
- ✨ mqtt-client 添加直接使用 MqttPublishBuilder 发布消息
- ✨ mqtt-client 添加 disconnectBeforeStop 配置（默认 true），断开连接前是否发送 disconnect 消息，感谢 `@steven` 反馈（gitee #ICXY4A）
- ✨ mica-mqtt-server 使用 ConcurrentHashMap 替代 IntObjectHashMap，优化内存会话管理
- ✨ mica-mqtt-server-spring-boot-starter bean 加载顺序优化，避免出现提示
- ⬆️ 升级 mica-net 到 1.2.0，调整慢包攻击规则和支持 jackson3，感谢 `@well` 反馈（gitee #ICXF5N）

### v2.5.4 - 2025-08-29
- ✨ mica-mqtt-server 使用前缀树管理 MQTT 订阅。
- ✨ mica-mqtt-server 心跳超时小于等于0时，不开启心跳检测。（不建议这样使用）感谢 `@刘业兴` 反馈（gitee #ICTT2V）
- ✨ mica-mqtt-server solon 和 spring 插件，将 `@MqttServerFunction` 统一到 mica-mqtt-common 包中，不兼容。
- ✨ mica-mqtt-server solon 和 spring 插件，`@MqttServerFunction` 增加 topic 变量解析功能，支持解析 Map<String, String> 类型的 topic 中的 ${topicVars} 变量参数。
- ✨ mica-mqtt-client solon 和 spring 插件，将 `@MqttClientSubscribe` 统一到 mica-mqtt-common 包中，MqttClientTemplate 中的 `DEFAULT_CLIENT_TEMPLATE_BEAN` 常量定义移动到了 `@MqttClientSubscribe`，不兼容。
- ✨ mica-mqtt-client solon 和 spring 插件，`@MqttClientSubscribe` 注解订阅，增加 topic 变量解析功能，支持解析 Map<String, String> 类型的 topic 中的 ${topicVars} 变量参数。
- ✨ mica-mqtt-codec 移除了 MqttCodecUtil 中的 `isValidPublishTopicName` 方法 ，直接使用 `isTopicFilter` 校验发布主题名称是否包含通配符。
- ✨ mica-mqtt-codec 包调整，重命名类名、方法名，重构 MQTT 消息构建器类（为后续方便做准备），不兼容。
- ✨ mica-mqtt-common `TopicUtil` 调整 validateTopicFilter 方法，移除了对空白字符的校验。（注意：emqx 支持使用空白字符，mosquitto 不支持）。
- ✨ `TopicUtil` 和 `MqttCodecUtil` 增加对 topic 中空白符的日志提示。感谢 `@长草颜团子` 反馈（gitee #26）

### v2.5.3 - 2025-08-03
- ✨ mica-mqtt-server-spring-boot-starter 支持注解 `@MqttServerFunction` 监听
- ✨ mica-mqtt-server-solon-plugin 支持注解 `@MqttServerFunction` 监听
- ✨ mica-mqtt-client-solon-plugin 更新 `solon-configuration-metadata.json`
- ✨ mica-mqtt-codec `ReasonCode` 统一移动到 `codes` 包（不影响老用户升级）

### v2.5.2 - 2025-07-27
- 🐛 mica-mqtt-server 修复启动报错（影响范围 `2.5.0` ~ `2.5.1`），感谢 `CoderKK` 反馈（gitee #ICOQ3Q）

### v2.5.1 - 2025-07-24
- ✨ mica-mqtt-server 优化 sse mcp，添加 sse 心跳
- ✨ mica-mqtt-client 内置 ssl SNI 支持，感谢 `sword007`、`@TomatoLay` 反馈（gitee #ICKBAY #ICEANP）
- ✨ mica-mqtt-client 支持多网卡下指定网卡 `bindIp`（网卡对应IP）和 `bindNetworkInterface`（网卡名） 配置（2个方法使用任意一个即可）。感谢 `@iovera` 反馈（gitee #ICO699)
- 🐛 mica-mqtt-client 高CPU下 packetId 生成超限，感谢 `@火焰之魂` 反馈（gitee #ICLXC3）

### v2.5.0 - 2025-07-12
- ✨ mica-mqtt X AI，mica-mqtt-server 支持大模型 mcp
- ✨ mica-mqtt-server 支持同时配置多协议支持，拆分 `http(默认端口18083)` 和 `websocket(默认端口8083)`，使统计更加准确
- ✨ mica-mqtt-server spring、solon 插件删除不推荐使用的 `EventMqttMessageListener`
- ✨ mica-mqtt-server 调整保留消息的规则，支持 `$retain` 带存储周期的保留消息 感谢 `@tan90` pr #ICB9I2 #23
- ✨ mica-mqtt-client 删除 `IMqttClientMessageIdGenerator` 接口合入 `IMqttClientSession` 接口
- ✨ mica-mqtt-client 默认 mqtt5.0，cleanSession 改为 cleanStart 感谢 `@tan90` 反馈 (gitee #IBKKAG)
- ✨ mica-mqtt-client MqttClient 和 MqttClientTemplate 支持通过代理接口来进行Publish 感谢 `@galaxy-sea` pr (github #100)
- ✨ mica-mqtt-codec 完全同步成私服版，将 MqttProperties 内部类拆解出来，方便使用
- ✨ mica-mqtt client、server solon 插件添加对 [Solon IDEA](https://plugins.jetbrains.com/plugin/21380-solon) 插件配置提示支持。
- ✨ 移除 mica-mqtt-broker，未来重构
- ✨ 统一参数命名，userName 统一为 username。
- ✨ 优化部分日志，使用中文，方便大家排查问题

### v2.4.9 - 2025-06-27
- 🐛 mqtt server 修复 gitee #ICID15

### v2.4.8 - 2025-06-20
- ✨ mica-mqtt-client-spring-boot-starter `MqttClientSubscribeDetector` bean 配置改成 `static` 方法。
- ✨ mica-mqtt-server 调整保留消息标志位的规则。

### v2.4.7 - 2025-06-02
- ✨ mica-mqtt-client、mica-mqtt-server publish相关接口支持object发送 (github #98) 感谢 `@galaxy-sea` 贡献
- ✨ mica-mqtt-client 调整 MqttClient#reconnect 策略，（gitee #IBY5LQ）感谢 `@拉风的CC` 反馈。
- ✨ mica-mqtt-codec MqttCodecUtil#isTopicFilter 代码优化改为逆序循环
- ✨ mica-mqtt-codec 代码优化详见： https://github.com/netty/netty/pull/15227
- ✨ mica-net-http http api 响应头 name 不转换成小写
- 🔧 mica-mqtt-common 更新 `module-info.java` 添加序列化模块
- 🐛 mica-net-utils DefaultThreadFactory 不应该共用。

### v2.4.6 - 2025-05-19
- ✨ mica-mqtt-client-spring-boot-starter MqttDeserializer 接口重写，支持泛型调用 (github #95) 感谢 `@galaxy-sea` 贡献
- ✨ mica-mqtt-client 批量订阅兼容 mqtt 3.1.1 部分 broker 只返回一个 reasonCode 的情况。感谢 `@Jacky` 反馈
- ✨ mica-mqtt-server-solon-plugin 添加对 metrics 指标的支持
- ✨ mica-mqtt-client-solon-plugin 注解订阅支持自定义序列化（默认 json 序列化）和泛型

### v2.4.5 - 2025-05-06
- ✨ mica-mqtt-client-spring-boot-starter 的 `@MqttClientSubscribe` 注解支持自定义反序列化。
- ✨ 优化代码 Spring Boot Client 可以自定义 MqttClientSubscribeDetector github #90 感谢 `@galaxy-sea` 贡献
- ✨ 升级 mica-net 到 1.1.6，解决 eclipse paho mqtt websocket client 连接 mica-mqtt server 报错
- ✨ 依赖调整，减少 example 示例项目的安全提示
- 🐛 解决服务端重启时 client有消息发送，导致 client 无法正常重连 gitee #IC4DWT 感谢 `@wtjperi2003` 反馈
- 🐛 同步 netty mqtt codec Fix the assignment error of maxQoS parameter in ConnAck Properties

### v2.4.4 - 2025-04-13
- ✨ mica-mqtt-server，更好的兼容 Android 环境。github #81 感谢 `@KittenBall` 的联调测试。

### v2.4.3 - 2025-03-23
- ✨ Central Portal 开始支持 Snapshots（仅存储90天，需尽快切到最新的正式版），dev 分支提交后 Github action 自动发布快照版。
- ✨ 精简，删除没有用到的代码，下沉到 mica-net。
- ✨ mica-mqtt-client 添加 heartbeatMode 和 heartbeatTimeoutStrategy，用于某些弱网场景 gitee #IBSMZ7 感谢 `@拉风的CC` 反馈。
- ✨ mica-mqtt-server 默认依赖上 mica-net-http，不再需要手动添加依赖，简化使用。
- ✨ mica-mqtt-server-spring-boot-starter MqttServerTemplate 暴露 `getMqttServer()` 方法，方便使用。
- ✨ mica-mqtt-server-spring-boot-starter 兼容存在 `MeterRegistry` 类，但是 `MeterRegistry` bean 不存在的情况。gitee #IBLBCY 感谢 `@xxg` 反馈。

### v2.4.2 - 2025-01-24
- ✨ mica-mqtt-client Spring Boot stater 和 solon 插件添加工作线程数配置 `bizThreadPoolSize` (默认：2，如果消息量大，业务复杂处理慢，例如做emqx消息转发处理，可调大此配置)。
- ✨ mica-mqtt-client Spring Boot stater 和 solon 插件添加 MQTT5.0 的 `sessionExpiryIntervalSecs` 配置 gitee #IBIE27 感谢 `@cyber` 反馈。
- ✨ mica-mqtt-client 调整重连重新订阅逻辑，Spring Boot stater 和 solon 插件 `@MqttClientSubscribe` 注解订阅，保留 session 重连时不丢失消息 gitee #IBIE27 感谢 `@cyber` 反馈。
- ✨ mica-mqtt-client DefaultMqttClientSession 移除 `final` 修饰，方便继承自定义。
- ✨ mica-mqtt-client 将 clientId 绑定到 context 上，可以使用 `context.getId()` 获取，方便多 mqtt client 实例下使用，gitee #IBHHB1 感谢 `@cv` 反馈。
- ✨ mica-mqtt-server proxy 代理协议简化，已测底抽象到 mica-net。
- ✨ mica-mqtt-common 调整 `TopicUtil`，支持原生 Android，gitee #IBJBFL 感谢 `@DeanNode` 反馈。
- ✨ mica-mqtt-server 默认的 nodeName 改为随机 `nanoId`，支持原生 Android，gitee #IBJBFL 感谢 `@DeanNode` 反馈。
- ✨ 将 MqttServerCustomizer 和 MqttClientCustomizer 抽到 mica-mqtt-server、mica-mqtt-client 方便组件封装，需要调整包名，请先将老的包导入删除，idea 会自动引入新的包。
- 🐛 mica-mqtt-client-spring-boot-starter 修复 Spring Boot 3.2 启动时出现警告 gitee #IBITP5 感谢 `@cyber` 反馈。

### v2.4.2-M2 - 2025-01-23
- ✨ mica-mqtt-client Spring boot stater 和 solon 添加工作线程数配置 `bizThreadPoolSize` 。
- ✨ mica-mqtt-server proxy 代理简化，已测底抽象到 mica-net。
- ✨ mica-mqtt-common 调整 TopicUtil，支持原生 Android，gitee #IBJBFL 感谢 `@DeanNode` 反馈。
- ✨ mica-mqtt-server nodeName 改为随机 nanoId ，支持原生 Android，gitee #IBJBFL 感谢 `@DeanNode` 反馈。
- 🐛 mica-mqtt-client-spring-boot-starter 修复 Spring Boot 3.2 启动时出现警告 gitee #IBITP5 感谢 `@cyber` 反馈。
- ⬆️ 升级 mica-net 到 1.0.12，tcp server 如果非 debug 不开启版本信息等打印，方便支持 Android（Android 下没有 ManagementFactory）

### v2.4.2-M1 - 2025-01-17
- ✨ mica-mqtt client 调整重连重新订阅的逻辑 gitee #IBIE27 感谢 `@cyber` 反馈。
- ✨ mica-mqtt client solon 和 spring boot 插件添加 MQTT5.0 的 sessionExpiryIntervalSecs 配置 gitee #IBIE27  感谢 `@cyber` 反馈。
- ✨ mica-mqtt client DefaultMqttClientSession 移除 final 修饰，方便继承自定义。
- ✨ mica-mqtt client 将 clientId 绑定到 context 上，可以使用 `context.getId()` 获取，gitee #IBHHB1 感谢 `@cv` 反馈。
- ✨ 将 MqttServerCustomizer 和 MqttClientCustomizer 抽到 mica-mqtt-server、mica-mqtt-client 方便组件封装 gitee #IBIJDF 感谢 `@cyber` 反馈

### v2.4.1 - 2025-01-04
- ✨ mqtt server 统一 topic 订阅、发布认证日志方便排查问题。
- ✨ mqtt server 添加 PROXY protocol v1 支持，nginx 可开启 tcp proxy_protocol on; 时转发源 ip 信息。
- 📝 修复文档 maven 坐标错误。
- 🐛 修复 spring boot 项目使用全局懒加载 topic无法订阅 gitee #IBFIV8 感谢 `@xixuanhao` 反馈

### v2.4.0 - 2024-12-07
- ✨ http api 添加 `stats`、`clients` 列表和 `client详情` 接口。
- ✨ MqttServer 和 MqttServerTemplate 添加 `getClientInfo` `getClients` 系列客户端信息接口。
- ✨ MqttServer 和 MqttServerTemplate 添加 `getSubscriptions` 获取客户端订阅列表接口。
- ✨ MqttServer 和 MqttServerTemplate 添加 `getStat` 统计接口。
- 🚚 调整 maven groupId `net.dreamlu` 到新的 `org.dromara.mica-mqtt`。
- 🚚 调整包名 `net.dreamlu.iot.mqtt` 到新的 `org.dromara.mica.mqtt`，其他均保持不变。
- 🚚 切换到 central sonatype，central sonatype 不支持快照版，mica-mqtt 不再发布快照版。
- 🐛 修复订阅发送时机问题 gitee #IB72L6 感谢 `@江上烽` 反馈

### v2.4.0-M2 - 2024-12-01
- ✨ mica-mqtt-server 暴露获取 clientId 和状态统计接口
- 🐛 修复订阅发送时机问题 gitee #IB72L6 感谢 `@江上烽` 反馈

### v2.4.0-M1 - 2024-11-24
- ✨ 调整 groupId 到 org.dromara.mica-mqtt
- 🚚 切换包名到 org.dromara
- 🚚 切换到 central sonatype， central sonatype 不支持快照版

### v2.3.9 - 2024-11-16
- ✨ ssl 支持 **PKCS12** 证书，根据文件后缀自动判断 `.jks、.keystore` 识别为 **JKS证书**，`.p12、.pfx` 识别成 **PKCS12证书**。其他默认成**JKS**
- ✨ 优化 **Solon** 版本依赖（仅编译依赖），兼容 `2.8.0` 和 `2.8.0` 以上版本。

### v2.3.8 - 2024-09-26
- ✨ 升级到 solon v3, 调整 solon 版本兼容
- 🐛 mica-net 心跳支持了 `keepAliveBackoff`，mica-mqtt 漏改规则（影响范围：mica-mqtt server 开源版，私服版无此问题。） gitee #IAW9FC 感谢 `tan90` 反馈。

### v2.3.7 - 2024-09-22
- ✨ 优化 Mqtt server starter 添加 schedule 系列方法。
- ✨ MqttClient schedule 系列方法下层到底层，方法改造。

### v2.3.6 - 2024-09-14
- ✨ mica-mqtt server 和 client 优化 stop，支持 stop 后重新配置再启动（注意：需要重新配置，因为老的线程池已经停止）。
- ✨ mica-mqtt server 和 client Spring boot starter 支持 Spring boot devtools 热启动。
- ✨ `FastJsonMessageSerializer` 重构为 `JsonMessageSerializer`。
- ✨ 添加 `module-info.java` 方便模块化。

### v2.3.5 - 2024-09-01
- ✨ 新增 `SSLEngineCustomizer`，用于自定义 tls 协议版本和加密套件。
- ✨ !20 修改了 solon 插件的默认配置数值，感谢 `@peigen` pr。

### v2.3.4 - 2024-08-10
- ✨ mica-mqtt 合并 `mica-mqtt-client-solon-plugin` 和 `mica-mqtt-server-solon-plugin` 感谢 `@peigenlpy`
- ✨ jfinal 插件重命名为 `mica-mqtt-client-jfinal-plugin` 和 `mica-mqtt-server-jfinal-plugin`
- 🐛 mica-mqtt-server 修复分组订阅删除，感谢 `@tangjj` 反馈。

### v2.3.3 - 2024-07-22
- ✨ mica-mqtt-server 可停止，同步捐助版。
- ✨ mica-mqtt-server 添加 schedule 系列方法，同步捐助版。
- ✨ mica-mqtt 代码优化 TopicUtil 优化 getTopicFilter 方法。
- ✨ mica-mqtt 优化 AckTimerTask 和 retry 重发日志。gitee #IABQ7L 感谢 `@tan90` 反馈。
- ✨ mica-mqtt-client-spring-boot-starter 更加方便自定义 MqttClientTemplate。
- ✨ mica-mqtt-client-spring-boot-starter MqttClientTemplate 暴露更多方法，方便使用。
- ✨ mica-mqtt-example 添加 ssl 测试代码
- 🐛 mica-mqtt-client 修复 ssl 服务端重启问题 gitee #IA9FFW #IAEHOD 感谢 `@geekerstar` `@hangrj` 反馈。

### v2.3.1 - 2024-06-25
- ✨ mica-mqtt-server 重构心跳，心跳检测模式默认为：最后接收的数据时间。gitee #I9R0SN #IA69SM 感谢 `@HY` `@tan90` 反馈。
- ✨ mica-mqtt-server 优化端口占用的异常提示，方便排查。
- ✨ mica-mqtt client 使用 mica-net 内置的心跳检测，内置心跳已重构。
- ✨ mica-mqtt-client 重连不管服务端是否存在 session 都发送订阅。gitee #I9VIUV 感谢 `@xiaochonzi` 反馈。
- ✨ 快照版也打 source jar 方便使用。
- ✨ 添加 renovate bot 方便更新依赖和插件版本。
- ✨ 优化 issue.yml 和 github action。

### v2.3.0 - 2024-05-26
- ✨ mica-mqtt 优化 MqttQoS 枚举，改为 `MqttQoS.QOS0`，方便使用（不兼容）。
- ✨ mica-mqtt-client 同步私服部分功能，支持 stop 完全停止。
- ✨ mica-mqtt-client 同步私服部分功能，MqttClient 都添加了 `schedule`、`scheduleOnce` 方法，（**耗时任务，请务必自定义线程池**）
- ✨ mica-mqtt-server 优化设备离线，简化代码。
- ✨ mica-mqtt-server 用户绑定使用 tio 内置 `Tio.bindUser(context, username)`。
- 🐛 修复 @MqttClientSubscribe 类型错误时的异常提示。
- 🐛 mica-mqtt-client 修复重连可能失败的问题 gitee #I9RI8E 感谢 `@YYGuo` 反馈。

### v2.2.13 - 2024-05-12
- ✨ mica-mqtt-codec MqttVersion 添加版本全名。
- ✨ mica-mqtt-codec MqttConnectReasonCode 添加中文说明。
- 🐛 mica-mqtt-server 保留消息下发时没有订阅也应该先存储 gitee #I9IYX1。

### v2.2.12 - 2024-04-16
- 🐛 mica-mqtt-server 遗嘱消息发送判断

### v2.2.11 - 2024-04-13
- ✨ mica-mqtt-client-spring-boot-starter 简化 MqttClientTemplate 构造，方便自定义。
- ✨ mica-mqtt-client-spring-boot-starter 优化 spring event mqtt client 连接监听。
- ✨ mica-mqtt-client-spring-boot-starter 优化注解订阅。
- 🐛 mqtt-client 修复 mqtt5 props 和遗嘱同时配置时连接编码问题。

### v2.2.10 - 2024-03-23
- ✨ mica-mqtt-client 优化 client publish 时还没有认证的情况。
- ✨ mica-mqtt-client-spring-boot-starter 优化注解订阅，支持 clean session false 重启接收消息。 

### v2.2.9 - 2024-02-25
- ✨ mica-mqtt-server 拦截器 IMqttMessageInterceptor 添加 onAfterConnected 方法，方便在连接时做黑名单等功能。
- ✨ mica-mqtt-client 添加私服版客户端全局订阅功能和添加使用文档。
- 💥 mica-mqtt-common 删除弃用的 ThreadUtil。

### v2.2.8 - 2024-01-19
- ✨ jfinal-mica-mqtt-client 启动改为同步连接。
- 🐛 mica-mqtt-client 修复 `isConnected` 判断。`2.2.7` 中存在此问题。
- ⬆️ 依赖升级

### v2.2.7 - 2024-01-03
- ✨ mica-mqtt-server mqttws开启了ssl后，使用mqtt.js去连接，多刷新几次就会超时 gitee #I8LCMY 
- ✨ mica-mqtt-example 优化 graalvm 配置，感谢 github `@litongjava` 反馈

### v2.2.6 - 2023-11-26
- ✨ mica-mqtt-server 添加 `webConfigCustomize` 支持自定义 http 和 ws 配置，可用于 gitee #I8HF7P
- ✨ mica-mqtt-client 添加连接测试功能 connectTest gitee #I8J35M 感谢 `@彭蕾` 反馈
- ✨ mica-mqtt-example 更新 graalvm 配置

### v2.2.5.1 - 2023-11-01
- 💩 mica-mqtt-client mqttExecutor 方法参数类型漏改。

### v2.2.5 - 2023-10-05
- ✨ mqtt 业务线程池支持自定义设置为 java21虚拟线程。
- ✨ 更新 GitHub action，java17 改为 java21。
- ✨ ThreadUtil 弃用（暂时未删），切换到 mica-net 中的 ThreadUtils。

### v2.2.4 - 2023-09-02
- ✨ 合并去年开源之夏的服务端共享订阅和完善（捐助VIP版采用 topic 树存储，跟 topic 数无关，百万 topic 性能依旧）。
- ✨ 优化 topic 检验
- 🐛 相同 clientId 订阅相同 匹配 topic 应该取最大的qos gitee #I7WWPN

### v2.2.3 - 2023-07-23
- ✨ mqtt server http api publish 不按 clientId 进行路由（无实际意义），而是按 topic，规则改为同 emqx。
- ✨ mqtt server http api publish 触发 onMessage 消息监听。
- ⬆️ 依赖升级

### v2.2.2 - 2023-06-17
- ✨ mica-mqtt-client 心跳包日志受 debug 控制
- ✨ mica-mqtt-broker 的集群改为 redis stream 实现。
- 🐛 修复 starter ssl truststorePass 配置，github #6 感谢 `@zkname` 反馈

### v2.2.1 - 2023-05-28
- ⚡️ mica-mqtt-client 共享订阅更好的兼容 emqx 高版本，gitee #I786GU
- ⬆️ 依赖升级

### v2.2.0 - 2023-05-14
- ✨ MqttPublishMessage payload 参数均由 `ByteBuffer` 改为 `byte[]`，简化代码，方便使用。
- 🐛 修复 高并发场景下取消订阅时报 ConcurrentModificationException github #5 感谢 `@yinyuncan` 反馈

### v2.1.2 - 2023-04-26
- ✨ mica-mqtt-client 支持 `reconnect(String ip, int port)` 转移到其他服务，订阅保留，连接成功时自动重新订阅。感谢 `@powerxie` 反馈
- ✨ 优化 `TopicUtil#getTopicFilter()` topic 占位符替换。
- ✨ 调整 mica-mqtt-client-spring-boot-starter 启动时机。`MqttClientCustomizer` 支持从数据库中获取配置。感谢 `@powerxie` 反馈
- 📝 修复迁移指南**ssl配置**文档错误
- 🐛 修复包长度计算错误，压测下协议解析异常 gitee #I6YOMD 感谢 `@powerxie` 反馈

### v2.1.1 - 2023-04-08
- ✨ mica-mqtt-server http-api 不再强制依赖 `fastjson` 还支持 `Jackson`、`Fastjson2`、`Gson`、`hutool-json` 和自定义, `@皮球` 反馈 gitee #I6O49D。
- ✨ mica-mqtt-codec 删除 `org.dromara.mica.mqtt.codec.ByteBufferUtil`，2.1.0 漏删。
- ✨ mica-mqtt-codec 兼容 qos大于0，messageId == 0，做 qos 降级处理，`@那一刹的容颜` 反馈，详见 gitee #I6PFIH
- ✨ mica-mqtt-codec maxClientIdLength 默认改为 64，gitee #I6P2CG
- ✨ mica-mqtt-client 优化链接时的遗嘱消息构建，默认为 qos0。`@tan90` 反馈 gitee #I6BRBV
- 🐛 mqtt-server 修复 mqtt.js websocket 空包问题，感谢群友反馈。
- 🐛 mqtt-server 修复 websocket mqtt 包长度判断问题。
- ⬆️ 依赖升级

### v2.1.0 - 2023-03-05
- ✨ 【不兼容】调整接口参数，方便使用
- ✨ 【不兼容】底层重构调整
- ✨ 兼容更多 Spring boot 版本，支持 `2.1.0.RELEASE` 以上版本。
- ✨ ssl 支持双向认证 gitee #I61AHJ 感谢 @DoubleH 反馈
- 🐛 修复遗嘱消息判断 gitee #I6BRBV 感谢 @tan90 反馈。
- 🐛 修复错别字 gitee #I6F2PA 感谢 @hpz 反馈
- ⬆️ 依赖升级

### v2.0.3 - 2022-09-18
- ✨ 完善 ssl 方法，方便使用。
- ⬆️ 依赖升级，避免依赖导致的 bug。

### v2.0.2 - 2022-09-13
- 🐛 彻底修复解码异常: `BufferUnderflowException`。

### v2.0.1 - 2022-09-12
- ✨ 优化 MqttWebServer 配置。
- ✨ mica-mqtt-example 添加华为云iot连接示例。
- ✨ mica-mqtt-example 改为使用 tinylog。
- 🐛 修复解码异常: `BufferUnderflowException`。

### v2.0.0 - 2022-09-04
- ✨ mica mqtt server 完善方法，方便使用。
- ✨ 切换到自维护的 java8 t-io，注意：升级了 t-io 部分类名变更。

### v1.3.9 - 2022-08-28
- ✨ mica-mqtt server 添加消息拦截器，gitee #I5KLST
- ✨ mica-mqtt client、server ack 优化和完善，可自定义 ackService。
- ✨ mica-mqtt client stater MqttClientTemplate 完善，统一调整客户端示例。
- ✨ mica-mqtt client 优化客户端心跳和心跳日志优化。
- ✨ mica-mqtt client 订阅代码优化。
- ✨ mica-mqtt codec 代码优化。
- ✨ test 代码优化，更加符合 junit5 规范。
- 🐛 mqtt client Qos2 修复。

### v1.3.8 - 2022-08-11
- ✨ mica-mqtt codec 代码优化。
- ✨ mica-mqtt server 使用 Spring event 解耦消息监听。
- ✨ mica-mqtt client stater，@MqttClientSubscribe topic 支持其他变量 ${productKey} 自动替换成 +。
- 📝 添加演示地址
- 🐛 修复 mica-mqtt client 心跳发送问题。gitee #I5LQXV 感谢 `@iTong` 反馈。

### v1.3.7 - 2022-07-24
- ✨ 添加 mica-mqtt jfinal client 和 server 插件。
- ✨ mica-mqtt server 代码优化，useQueueDecode 默认为 true。 
- ✨ mica-mqtt client 监听回调代码优化。
- 📝 添加赞助，让你我走的更远！！！
- ⬆️ 依赖升级。

### v1.3.6 - 2022-06-25
- ✨ mica-mqtt 统一调整最大的消息体和一次读取的字节数。
- ✨ mica-mqtt client 简化 ssl 开启。
- ✨ mica-mqtt server 添加默认的账号密码配置。
- ⬆️ 依赖升级

### v1.3.4 - 2022-06-06
- ✨ mica-mqtt starter 使用 Spring event 解耦 mqtt client 断连事件。
- ✨ mica-mqtt server `IMqttConnectStatusListener#offline` 方法添加 `reason` 断开原因字段。
- ✨ 添加赞助计划。**捐助共勉，让你我走的更远！！！**
- 🐛 修复 http api 响应问题。

### v1.3.3 - 2022-05-28
- ✨ mica-mqtt 优化线程池。
- ✨ mica-mqtt 添加 Compression 压缩接口。
- ✨ mica-mqtt 添加 kafka TimingWheel 重构 ack。
- ✨ mica-mqtt server 添加 `MqttClusterMessageListener` 方便集群消息处理。
- ✨ mica-mqtt client 优化客户端取消订阅逻辑，gitee #I5779A 感谢 `@杨钊` 同学反馈。
- ⬆️ 升级 fastjson 到 1.2.83。

### v1.3.2 - 2022-05-09
- ✨ mica-mqtt topic 匹配完善。
- ✨ mica-mqtt 订阅、发布时添加 topicFilter、topicName 校验。

### v1.3.1 - 2022-05-08
- ✨ mica-mqtt-broker 默认开启 http 和 basic auth。
- ✨ mica-mqtt server 添加服务端共享订阅接口，方便开源之夏学生参与。
- ✨ mica-mqtt server 添加 IMqttSessionListener。
- ✨ mica-mqtt server publish 保留消息存储。
- ✨ mica-mqtt server 统一 http 响应模型、优化 http 请求判断。
- ✨ mica-mqtt server 优化 MqttHttpRoutes，添加获取所有路由的方法。
- ✨ mica-mqtt server 完善 Result 和 http api。
- ✨ mica-mqtt server http api 添加 endpoints 列表接口。
- ✨ mica-mqtt client 添加同步连接 connectSync 方法。
- ✨ mica-mqtt client 优化 bean 依赖，减少循环依赖可能性。
- 🐛 重构 mqtt topic 匹配规则，提升性能减少内存占用，修复 gitee #I56BTC
- ⬆️ spring boot、mica 版本升级

### v1.3.0 - 2022-04-17
- ✨ mica-mqtt mqtt-server 简化，默认多设备可以直接互相订阅和处理消息。
- ✨ mica-mqtt server、client 添加 `tioConfigCustomize` 方法，方便更大程度的自定义 TioConfig。
- ✨ 拆分 mica-mqtt-client-spring-boot-starter 和 mica-mqtt-server-spring-boot-starter gitee #I4OTC5
- ✨ mica-mqtt-client-spring-boot-example 添加重连动态更新 clientId、username、password 示例。
- ✨ mica-mqtt server 添加根据踢出指定 clientId 的 http api 接口。
- ✨ mica-mqtt server IMqttConnectStatusListener api 调整，添加用户名字段。
- ✨ mica-mqtt server IMqttMessageListener 不再强制要求实现。
- ✨ 使用 netty IntObjectHashMap 优化默认 session 存储。
- ✨ 添加 github action，用于自动构建开发阶段的 SNAPSHOT 版本。
- ✨ 示例项目拆分到 example 目录，mica-mqtt client、server starter 拆分到 starter 目录。
- ⬆️ 依赖升级.

### v1.2.10 - 2022-03-20
- ✨ mica-mqtt server 添加 MQTT 客户端 keepalive 系数 `keepalive-backoff`。
- ✨ mica-mqtt client、server 调整发布的日志级别为 debug。
- ✨ mica-mqtt client 优化 javadoc。
- ✨ mica-mqtt client 重连时，支持重新设置新的鉴权密码。

### v1.2.9 - 2022-03-06
- ✨ mqttServer#publishAll() 日志级别调整 gitee #I4W4IS
- ✨ @MqttClientSubscribe 支持 springboot 配置 gitee #I4UOR3
- ✨ mica-mqtt client 代码优化
- ✨ mica-mqtt-spring-boot-example 拆分

### v1.2.8 - 2022-02-20
- ✨ mica-mqtt server 优化连接 connect 日志。
- ✨ mica-mqtt server 代码优化。
- ✨ mica-mqtt server 添加 statEnable 配置，默认关闭，开启 Prometheus 监控，需要设置为 true。
- ✨ mica-mqtt client 添加 statEnable 配置，默认关闭。
- ✨ mica-mqtt client 优化默认线程池。

### v1.2.7 - 2022-02-13
- ✨ mica-mqtt-spring-boot-starter 完善。
- ✨ mica-mqtt client 考虑一开始就没有连接上服务端的情况。
- ✨ mica-mqtt client 添加 isConnected 方法
- ✨ mica-mqtt client、server connectListener 改为异步
- ✨ mica-mqtt server ChannelContext 添加用户名，使用 (String) context.get(MqttConst.USER_NAME_KEY) 获取。
- ✨ websocket ssl 配置
- ✨ 尝试新版 graalvm
- 🐛 修复多个 mica mqtt client 消息id生成器隔离。

### v1.2.6 - 2022-01-19
- ✨ mica-mqtt-client 支持 `$share`、`$queue` 共享订阅

### v1.2.5 - 2022-01-16
- ✨ mica mqtt server 调整发布权限规则。
- ✨ mica mqtt server 自定义接口的异常处理。
- ✨ mica mqtt server 放开 tio 队列配置。
- ✨ mica mqtt client publish 添加一批 byte[] payload 参数方法。
- ✨ mica-mqtt-model DefaultMessageSerializer 重构，**不兼容**。
- 📝 添加日志，避免遗忘。
- 🐛 http websocket 都不开启并排除 tio-websocket-server 依赖时 gitee  #I4Q3CP

### v1.2.4 - 2022-01-09
- 🔥 mica-mqtt-core 排除一些不需要的依赖。
- 🔥 mica-mqtt-core http websocket 都不开启时，可以排除 tio-websocket-server 依赖。
- ✨ mica-mqtt-core MqttTopicUtil 改名为 TopicUtil。
- ✨ mica-mqtt-spring-boot-starter `@MqttClientSubscribe` 支持 IMqttClientMessageListener bean。
- ✨ mica-mqtt-spring-boot-starter `@MqttClientSubscribe` 支持自定义 MqttClientTemplate Bean。
- ✨ mica-mqtt-spring-boot-starter 完善。
- ✨ mica-mqtt-codec 缩短 mqtt 版本 key。
- 🐛 mica-mqtt-codec 修复 will message。

### v1.2.3 - 2022-01-03
- ✨ mica-mqtt-spring-boot-starter `@MqttClientSubscribe` value 改为数组，支持同时订阅多 topic。
- ✨ mica-mqtt-core 缓存 TopicFilter Pattern。
- ✨ mica-mqtt-core 优化客户端和服务端订阅逻辑 `IMqttServerSubscribeValidator` 接口调整。
- ✨ mica-mqtt client 添加批量订阅。
- ✨ mica-mqtt client 添加批量取消订阅。
- ✨ mica-mqtt client 添加客户端是否断开连接。
- ✨ mica-mqtt client 客户端断开重新订阅时支持配置批次大小。
- 🔖 mica-mqtt client 订阅 `IMqttClientMessageListener` 添加 `onSubscribed` 默认方法。
- ⬆️ mica-mqtt-example 升级 log4j2 到 2.17.1

### v1.2.2 - 2021-12-26
- ✨ mica-mqtt server 添加发布权限接口，无权限直接断开连接，避免高级别 qos 重试浪费资源。
- ✨ mica-mqtt-broker 优化节点信息存储
- ✨ mica-mqtt client 重复订阅优化。感谢 `@一片小雨滴`
- ✨ mica-mqtt client 抽象 IMqttClientSession 接口。
- 🐛 修复重构 AbstractMqttMessageDispatcher 保持跟 mica-mqtt-broker 逻辑一致 gitee #I4MA6A 感谢 `@胡萝博`
- ⬆️ mica-mqtt-example 升级 log4j2 到 2.17.0

### v1.2.1 - 2021-12-11
- ✨ mica-mqtt 优化 topic 匹配。
- ✨ mica-mqtt client disconnect 不再自动重连 gitee #I4L0WK 感谢 `@willianfu`。
- ✨ mica-mqtt client 添加 retryCount 配置 gitee #I4L0WK 感谢 `@willianfu`。
- ✨ mica-mqtt-model message 添加 json 序列化。
- ✨ mica-mqtt-broker 重新梳理逻辑。
- 🐛 mica-mqtt-spring-boot-starter 在 boot 2.6.x 下 bean 循环依赖 gitee #I4LUZP 感谢 `@hongfeng11`。
- 🐛 mica-mqtt server 同一个 clientId 踢出时清除老的 session。
- 🐛 mica-mqtt server 集群下一个 clientId 只允许连接到一台服务器。
- 🐛 mica-mqtt client 修复 IMqttClientConnectListener onDisconnect 空指针。
- 📝 mica-mqtt-model 添加 README.md

### v1.2.0 - 2021-11-28
- ✨ mqtt-mqtt-core client IMqttClientConnectListener 添加 onDisconnect 方法。gitee #I4JT1D 感谢 `@willianfu` 同学反馈。
- ✨ mica-mqtt-core server IMqttMessageListener 接口调整，不兼容老版本。
- ✨ mica-mqtt-broker 调整上下行消息通道。
- ✨ mica-mqtt-broker 添加节点管理。
- ✨ mica-mqtt-broker 调整默认的 Message 序列化方式，不兼容老版本。
- ✨ mica-mqtt-broker 优化设备上下线，处理节点停机的情况。
- ✨ 抽取 mica-mqtt-model 模块，方便后期支持消息桥接，Message 添加默认的消息序列化。 gitee #I4ECEO
- ✨ mica-mqtt-model 完善 Message 消息模型，方便集群。
- 🐛 mica-mqtt-core MqttClient 修复 ssl 没有设置，感谢 `@hjkJOJO` 同学反馈。
- 🐛 修复 websocket mqtt.js 需要拆包 gitee #I4JYJX 感谢 `@Symous` 同学反馈。
- 📝 完善 mica-mqtt-broker README.md，添加二开说明。
- 📝 统一 mica-mqtt server ip 文档。
- 📝 更新 README.md
- ⬆️ 升级 tio 到 3.7.5.v20211028-RELEASE AioDecodeException 改为 TioDecodeException，

### v1.1.4 - 2021-10-16
- ✨ 添加 uniqueId 概念，用来处理 clientId 不唯一的场景。详见：gitee #I4DXQU
- ✨ 微调 `IMqttServerAuthHandler` 认证，添加 uniqueId 参数。

### v1.1.3 - 2021-10-13
- ✨ 状态事件接口 `IMqttConnectStatusListener` 添加 ChannelContext 参数。
- ✨ 从认证中拆分 `IMqttServerSubscribeValidator` 订阅校验接口，添加 ChannelContext、clientId 参数。
- ✨ 认证 `IMqttServerAuthHandler` 调整包、添加 ChannelContext 参数。
- ✨ 完善文档和示例，添加默认端口号说明。
- ⬆️ 依赖升级

### v1.1.2 - 2021-09-12
- ✨ 添加 mica-mqtt-broker 模块，基于 redis pub/sub 实现 mqtt 集群。
- ✨ mica-mqtt-broker 基于 redis 实现客户端状态存储。
- ✨ mica-mqtt-broker 基于 redis 实现遗嘱、保留消息存储。
- ✨ mqtt-server http api 调整订阅和取消订阅，方便集群处理。
- ✨ mica-mqtt-spring-boot-example 添加 mqtt 和 http api 认证示例。
- ✨ 添加 mqtt 5 所有 ReasonCode。
- ✨ 优化解码 PacketNeededLength 计算。
- 🐛 修复遗嘱消息，添加消息类型。
- 🐛 修复 mqtt-server 保留消息匹配规则。

### v1.1.1 - 2021-09-05
- ✨ mqtt-server 优化连接关闭日志。
- ✨ mqtt-server 优化订阅，相同 topicFilter 订阅对 qos 判断。
- ✨ mqtt-server 监听器添加 try catch，避免因业务问题导致连接断开。
- ✨ mqtt-server 优化 topicFilters 校验。
- ✨ mqtt-client 优化订阅 reasonCodes 判断。
- ✨ mqtt-client 监听器添加 try catch，避免因业务问题导致连接断开。
- ✨ mqtt-client 添加 session 有效期。
- ✨ 代码优化，减少 codacy 上的问题。
- 🐛 mqtt-server 修复心跳时间问题。
- 🐛 修复 mqtt-server 多个订阅同时匹配时消息重复的问题。
- 🐛 mqtt-client 优化连接处理的逻辑，mqtt 连接之后再订阅。
- 🐛 修复 MqttProperties 潜在的一个空指针。

### v1.1.0 - 2021-08-29
- ✨ 重构，内置 http，http 和 websocket 公用端口。
- ✨ 添加 mica-core 中的 HexUtil。
- ✨ 添加 PayloadEncode 工具。
- ✨ ServerTioConfig#share 方法添加 groupStat。
- ✨ 考虑使用 udp 多播做集群。
- ✨ MqttServer、MqttServerTemplate 添加 close、getChannelContext 等方法。
- ✨ 重构 MqttServerConfiguration 简化代码。
- ✨ 配置项 `mqtt.server.websocket-port` 改为 `mqtt.server.web-port`。
- 📝 添加 JetBrains 连接。
- 🐛 修复默认的消息转发器逻辑。
- 🐛 修复 websocket 下线无法触发offline gitee #I47K13 感谢 `@willianfu` 同学反馈。 

### v1.0.6 - 2021-08-21
- ✨ 添加订阅 topicFilter 校验。
- ✨ 优化压测工具，更新压测说明，添加 tcp 连接数更改文档地址。
- ✨ mica-mqtt-example 添加多设备交互示例。
- ✨ 优化 mica-mqtt-spring-boot-example。
- ✨ 优化 deploy.sh 脚本。
- 🐛 优化解码异常处理。
- 🐛 修复心跳超时处理。
- ⬆️ 升级 spring boot 到 2.5.4

### v1.0.5 - 2021-08-15
- 🐛 修复编译导致的 java8 运行期间的部分问题，NoSuchMethodError: java.nio.ByteBuffer.xxx

### v1.0.3 - 2021-08-15
- ✨ mica-mqtt server 添加 websocket mqtt 子协议支持（支持 mqtt.js）。
- ✨ mica-mqtt server ip，默认为空，可不设置。
- ✨ mica-mqtt client去除 CountDownLatch 避免启动时未连接上服务端卡住。
- ✨ mica-mqtt client 添加最大包体长度字段，避免超过 8092 长度的包体导致解析异常。
- ✨ mica-mqtt client 添加连接监听 IMqttClientConnectListener。
- ✨ mica-mqtt 3.1 协议会校验 clientId 长度，添加配置项 maxClientIdLength。
- ✨ mica-mqtt 优化 mqtt 解码异常处理。
- ✨ mica-mqtt 日志优化，方便查询。
- ✨ mica-mqtt 代码优化，部分 Tio.close 改为 Tio.remove。
- ✨ mica-mqtt-spring-boot-example 添加 Dockerfile，支持 `spring-boot:build-image`。
- ✨ 完善 mica-mqtt-spring-boot-starter，添加遗嘱消息配置。
- ⬆️ 升级 t-io 到 3.7.4。

### v1.0.3-RC - 2021-08-12
- ✨ 添加 websocket mqtt 子协议支持（支持 mqtt.js）。
- ✨ mqtt 客户端去除 CountDownLatch 避免启动时未连接上服务端卡住。
- ✨ mica-mqtt 服务端 ip，默认为空，可不设置。
- ✨ 完善 mica-mqtt-spring-boot-starter，添加遗嘱消息配置。
- ✨ mqtt 3.1 协议会校验 clientId 长度，添加设置。
- ✨ mqtt 日志优化，方便查询。
- ✨ 代码优化，部分 Tio.close 改为 Tio.remove。
- ⬆️ 升级 t-io 到 3.7.4。

### v1.0.2 - 2021-08-08
- 📝 文档添加集群处理步骤说明，添加遗嘱消息、保留消息的使用场景。
- ✨ 去除演示中的 qos2 参数，性能损耗大避免误用。
- ✨ 遗嘱、保留消息内部消息转发抽象。
- ✨ mqtt server 连接时先判断 clientId 是否存在连接关系，有则先关闭已有连接。
- ✨ 添加 mica-mqtt-spring-boot-example 。感谢 wsq（ @冷月宫主 ）pr。
- ✨ mica-mqtt-spring-boot-starter 支持客户端接入和服务端优化。感谢 wsq（ @冷月宫主 ）pr。
- ✨ mica-mqtt-spring-boot-starter 服务端支持指标收集。可对接 `Prometheus + Grafana` 监控。
- ✨ mqtt server 接受连接时，先判断该 clientId 是否存在其它连接，有则解绑并关闭其他连接。
- ⬆️ 升级 mica-auto 到 2.1.3 修复 ide 多模块增量编译问题。

### v1.0.2-RC - 2021-08-04
- ✨ 添加 mica-mqtt-spring-boot-example 。感谢 wsq（ @冷月宫主 ）pr。
- ✨ mica-mqtt-spring-boot-starter 支持客户端接入和服务端优化。感谢 wsq（ @冷月宫主 ）pr。
- ✨ mica-mqtt-spring-boot-starter 服务端支持指标收集。可对接 `Prometheus + Grafana` 监控。
- ✨ mqtt server 接受连接时，先判断该 clientId 是否存在其它连接，有则解绑并关闭其他连接。

### v1.0.1 - 2021-08-02
- ✨ 订阅管理集成到 session 管理中。
- ✨ MqttProperties.MqttPropertyType 添加注释，考虑 mqtt V5.0 新特性处理。
- ✨ 添加 Spring boot starter 方便接入，兼容低版本 Spring boot。
- ✨ 调研 t-io websocket 子协议。
- 🐛 修复 java8 运行期间的部分问题，NoSuchMethodError: java.nio.ByteBuffer.xxx

### v1.0.1-RC - 2021-07-31
- ✨ 添加 Spring boot starter 方便接入。
- ✨ 调研 t-io websocket 子协议。

### v1.0.0 - 2021-07-29
- ✨ 基于低延迟高性能的 t-io AIO 框架。
- ✨ 支持 MQTT v3.1、v3.1.1 以及 v5.0 协议。
- ✨ 支持 MQTT client 客户端。
- ✨ 支持 MQTT server 服务端。
- ✨ 支持 MQTT 遗嘱消息。
- ✨ 支持 MQTT 保留消息。
- ✨ 支持自定义消息（mq）处理转发实现集群。
- ✨ 支持 GraalVM 编译成本机可执行程序。