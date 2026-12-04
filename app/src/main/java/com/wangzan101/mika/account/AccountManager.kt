package com.wangzan101.mika.account

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 账号生命周期管理（Laaper 新增）。
 *
 * 这是 [SupabaseAuth]（协议）与 [AccountStore]（加密落盘）之间的业务层，
 * 只做三件事：**维持当前状态、按需刷新、把失败翻译成用户能懂的话**。
 *
 * 三条设计原则，改之前请先读完：
 *
 * 1. **刷新失败 ≠ 会话失效。** 地铁里断网时 refresh 会失败，但 token 其实还能用。
 *    只有服务端明确回 401/403 才登出；网络错误一律保留会话，下次再试。
 *    否则用户坐趟地铁回来就发现"被登出、数据看不见了"，那是灾难。
 *
 * 2. **刷新必须串行。** GoTrue 的 refresh token 是一次性的（用了就换新的）。
 *    两个协程同时刷新，后到的那个会拿着已作废的 token 失败，还可能把新 token 也搞废。
 *    这里用 [refreshLock] 把刷新路径串起来，并在锁内二次检查"是不是别人已经刷过了"。
 *
 * 3. **本地模式是一等状态。** 没登录、没配置、登出了——都回到 [AccountState.Local]，
 *    功能一点不少。账号只增加「跨设备同步」，不减少任何东西。
 */
class AccountManager(
    private val auth: AuthBackend,
    private val store: SessionStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val _state = MutableStateFlow<AccountState>(AccountState.Local)
    val state: StateFlow<AccountState> = _state.asStateFlow()

    /** 最近一次失败原因，供 UI 提示；成功后清空。 */
    private val _lastError = MutableStateFlow<AuthError?>(null)
    val lastError: StateFlow<AuthError?> = _lastError.asStateFlow()

    private val refreshLock = Mutex()

    /** 当前会话（未登录时为 null）。UI 用它判断能否显示同步开关。 */
    val session: AccountSession?
        get() = (_state.value as? AccountState.SignedIn)?.session

    /** 账号功能在这个构建里可用吗（取决于 local.properties 是否填了 Supabase）。 */
    val isAvailable: Boolean
        get() = auth.isConfigured

    /** 当前用哪一种账号服务。界面据此决定显示哪些按钮（匿名/手机号/密码）。 */
    val backendKind: String
        get() = auth.kind

    /** 支持匿名开户吗——LAAP 账号不支持。 */
    val supportsAnonymous: Boolean
        get() = auth.supportsAnonymous

    /** 支持手机验证码吗——LAAP 账号不支持。 */
    val supportsPhoneOtp: Boolean
        get() = auth.supportsPhoneOtp

    /** 支持自助注册吗——LAAP 账号支持。 */
    val supportsRegister: Boolean
        get() = auth.supportsRegister

    /**
     * App 启动时调用一次：把上次登录的会话读回来。
     *
     * 读回来之后**立刻尝试刷新**（如果快过期了）——但不阻塞调用方：
     * 冷启动时网络可能还没就绪，等它就是在拖慢首屏。
     */
    fun restore() {
        val saved = runCatching { store.load() }.getOrNull()
        if (saved == null) {
            _state.value = AccountState.Local
            return
        }
        _state.value = AccountState.SignedIn(saved)
        if (saved.needsRefresh(clock())) {
            scope.launch { refreshIfNeeded() }
        }
    }

    /**
     * 开启账号（匿名）。不需要填任何东西，点一下就得到一个属于自己、数据已隔离的空间。
     *
     * 产品上这是「先给好处，再谈登录」：用户先拿到跨设备的基础设施，
     * 哪天想换手机了再绑邮箱。
     */
    suspend fun enableAnonymous(): AuthError? {
        if (!auth.isConfigured) return AuthError.NotConfigured.also { _lastError.value = it }
        if (!auth.supportsAnonymous) {
            return AuthError.NotSupported("当前账号服务不支持匿名开户，请用邮箱密码注册")
                .also { _lastError.value = it }
        }
        return when (val r = auth.signInAnonymously()) {
            is AuthResult.Success -> {
                adopt(r.session)
                null
            }
            is AuthResult.Failed -> r.error.also { _lastError.value = it }
        }
    }

    /** 用邮箱密码登录（跨设备恢复同一身份）。 */
    suspend fun signIn(email: String, password: String): AuthError? =
        when (val r = auth.signInWithPassword(email.trim(), password)) {
            is AuthResult.Success -> {
                adopt(r.session)
                null
            }
            is AuthResult.Failed -> r.error.also { _lastError.value = it }
        }

    /**
     * 注册新账号（LAAP 统一身份）。
     *
     * 注册成功即登录——服务端直接回令牌，不需要再去登一次。
     * Supabase 后端不支持（它的注册走匿名 + 绑邮箱），会返回 NotSupported。
     */
    suspend fun register(username: String, email: String, password: String): AuthError? =
        when (val r = auth.register(username.trim(), email.trim(), password)) {
            is AuthResult.Success -> {
                adopt(r.session)
                null
            }
            is AuthResult.Failed -> r.error.also { _lastError.value = it }
        }

    /** 发手机验证码。[e164] 必须是 E.164（`+86...`），上层的 11 位号码要先过 [PhoneNumber.toE164]。 */
    suspend fun sendPhoneCode(e164: String): OtpResult =
        auth.sendPhoneOtp(e164).also { r ->
            if (r is OtpResult.Failed) _lastError.value = r.error
        }

    /**
     * 验证码登录。新号码即注册，旧号码即登录——GoTrue 侧是同一个端点。
     *
     * 成功返回 null，失败返回具体原因。**已登录用户绑新号也会走这里**，
     * 所以不要在调用方假定“登录前才有会话”。
     */
    suspend fun verifyPhone(e164: String, code: String): AuthError? =
        when (val r = auth.verifyPhoneOtp(e164, code)) {
            is AuthResult.Success -> {
                adopt(r.session)
                null
            }
            is AuthResult.Failed -> r.error.also { _lastError.value = it }
        }

    /**
     * 把当前匿名身份绑定到邮箱。
     *
     * 返回成功**不代表已绑定**：Supabase 默认要用户点邮件里的确认链接。
     * 真正的"已绑定"标志是 [AccountSession.isAnonymous] 变 false，
     * 那要等确认后刷新会话才会到来。
     */
    suspend fun bindEmail(email: String): BindResult {
        val s = session ?: return BindResult.Failed(AuthError.Unauthorized("尚未登录"))
        val r = auth.bindEmail(s.accessToken, email.trim())
        if (r is BindResult.Failed) _lastError.value = r.error
        return r
    }

    /** 退出登录：清本地会话，回到纯本地模式。云端数据不动（那是用户的，不因登出而删）。 */
    suspend fun signOut() {
        session?.let { s ->
            // 网络失败不影响本地登出——用户点了登出就必须登出
            runCatching { auth.signOut(s.accessToken) }
        }
        runCatching { store.clear() }
        _state.value = AccountState.Local
        _lastError.value = null
    }

    /**
     * 需要时刷新会话。返回刷新后的会话；不需要刷新则原样返回。
     *
     * UI 在提交同步前调一次即可，不需要自己算过期时间。
     */
    suspend fun refreshIfNeeded(): AccountSession? = refreshLock.withLock {
        val current = session ?: return@withLock null
        if (!current.needsRefresh(clock())) return@withLock current

        val rt = current.refreshToken
        if (rt.isNullOrBlank()) {
            // 没有 refresh token 说明这个会话本来就不完整（理论上不该发生）
            _lastError.value = AuthError.Unauthorized("缺少刷新凭据，请重新登录")
            return@withLock current
        }

        when (val r = auth.refresh(rt)) {
            is AuthResult.Success -> {
                adopt(r.session)
                r.session
            }
            is AuthResult.Failed -> {
                _lastError.value = r.error
                // ★ 关键：只有明确"你无权"才登出。网络问题保留会话，下次再试。
                if (r.error is AuthError.Unauthorized) {
                    runCatching { store.clear() }
                    _state.value = AccountState.Local
                    null
                } else {
                    current
                }
            }
        }
    }

    private fun adopt(session: AccountSession) {
        _state.value = AccountState.SignedIn(session)
        _lastError.value = null
        runCatching { store.save(session) }
            .onFailure { _lastError.value = AuthError.Malformed("会话无法保存到本机：${it.message}") }
    }
}
