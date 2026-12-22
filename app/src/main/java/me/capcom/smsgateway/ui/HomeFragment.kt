package me.capcom.smsgateway.ui

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import me.capcom.smsgateway.modules.calls.CallerCardOverlay
import me.capcom.smsgateway.modules.calls.CallerCardPass
import me.capcom.smsgateway.modules.update.AppUpdate
import kotlin.concurrent.thread
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResultListener
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.capcom.smsgateway.BuildConfig
import me.capcom.smsgateway.MainActivity
import me.capcom.smsgateway.R
import me.capcom.smsgateway.data.entities.MessageWithRecipients
import me.capcom.smsgateway.databinding.FragmentHomeBinding
import me.capcom.smsgateway.databinding.ItemImRecentBinding
import me.capcom.smsgateway.domain.ProcessingState
import me.capcom.smsgateway.helpers.ClipCode
import me.capcom.smsgateway.helpers.SettingsHelper
import me.capcom.smsgateway.helpers.SubscriptionsHelper
import me.capcom.smsgateway.modules.connection.ConnectionService
import me.capcom.smsgateway.modules.events.EventBus
import me.capcom.smsgateway.modules.gateway.GatewayService
import me.capcom.smsgateway.modules.gateway.GatewaySettings
import me.capcom.smsgateway.modules.gateway.events.DeviceRegisteredEvent
import me.capcom.smsgateway.modules.localserver.LocalServerService
import me.capcom.smsgateway.modules.localserver.LocalServerSettings
import me.capcom.smsgateway.modules.localserver.events.IPReceivedEvent
import me.capcom.smsgateway.modules.messages.MessagesRepository
import me.capcom.smsgateway.modules.messages.MessagesSettings
import me.capcom.smsgateway.modules.orchestrator.OrchestratorService
import me.capcom.smsgateway.providers.LocalIPProvider
import me.capcom.smsgateway.providers.PublicIPProvider
import me.capcom.smsgateway.ui.dialogs.FirstStartDialogFragment
import org.koin.android.ext.android.inject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 홈 — 인슈어메이트 배치 (시안 ⑦).
 *
 * 원본(capcom6)의 조작은 **하나도 없애지 않았다** — 「내 서버 쓰기 / 폰 안 서버 쓰기 / 폰 켤 때 시작」과
 * 서버 자격 값은 「고급」 카드 안에 그대로 있다. 바뀐 것은 «먼저 보이는 것»의 순서다:
 * 연결 여부 → 내 번호 → 오늘 보냄 → 최근 보낸 문자.
 */
class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private val settingsHelper: SettingsHelper by inject()
    private val localServerSettings: LocalServerSettings by inject()
    private val gatewaySettings: GatewaySettings by inject()
    private val messagesSettings: MessagesSettings by inject()
    private val messagesRepo: MessagesRepository by inject()
    private val connectionService: ConnectionService by inject()

    private val events: EventBus by inject()

    private val localServerSvc: LocalServerService by inject()
    private val gatewaySvc: GatewayService by inject()

    private val orchestratorSvc: OrchestratorService by inject()

    /** 코드로 스위치를 바꿀 때 리스너가 되받아 도는 것을 막는다 */
    private var muteSwitches = false

    /** im12 · 「고급」 카드는 접어 두고 맨 아래 «고급 설정»을 눌렀을 때만 편다 */
    private var showAdvanced = false

    /** im12 · «허용이 안 눌리면» 카드는 문자 권한이 한 번 막힌 뒤에만 보인다(처음엔 권한 카드 하나만) */
    private var permissionBlockedOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setFragmentResultListener(FirstStartDialogFragment.REQUEST_KEY) { _, data ->
            when (FirstStartDialogFragment.getResult(data)) {
                FirstStartDialogFragment.Result.Canceled -> return@setFragmentResultListener

                FirstStartDialogFragment.Result.SignUp -> requestPermissionsAndStart()

                FirstStartDialogFragment.Result.SignIn -> {
                    val username = FirstStartDialogFragment.getUsername(data)
                    val password = FirstStartDialogFragment.getPassword(data)
                    lifecycleScope.launch {
                        try {
                            gatewaySvc.registerDevice(
                                requireContext(),
                                null,
                                GatewayService.RegistrationMode.WithCredentials(username, password)
                            )
                            requestPermissionsAndStart()
                        } catch (th: Throwable) {
                            toastRegisterFailed(th)
                        }
                    }
                }

                FirstStartDialogFragment.Result.SignInByCode -> {
                    val code = FirstStartDialogFragment.getCode(data)
                    lifecycleScope.launch {
                        try {
                            gatewaySvc.registerDevice(
                                requireContext(),
                                null,
                                GatewayService.RegistrationMode.WithCode(code)
                            )
                            requestPermissionsAndStart()
                        } catch (th: Throwable) {
                            toastRegisterFailed(th)
                        }
                    }
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)

        binding.textVersion.text = getString(R.string.im_version, BuildConfig.VERSION_NAME)
        binding.textConnectServer.text = shortServerName(gatewaySettings.serverUrl)

        binding.buttonSettings.setOnClickListener {
            requireActivity().findViewById<ViewPager2>(R.id.viewPager)?.currentItem =
                MainActivity.TAB_INDEX_SETTINGS
        }

        binding.buttonPermission.setOnClickListener { setupStage = SETUP_PERMISSION; requestPermissionsAndStart() }
        binding.buttonAppSettings.setOnClickListener { openAppDetails() }
        binding.buttonTypeCode.setOnClickListener {
            binding.layoutTypeCode.isVisible = true
            binding.buttonTypeCode.isVisible = false
        }
        binding.buttonAdvanced.setOnClickListener {
            showAdvanced = !showAdvanced
            renderCards()
        }

        binding.buttonBattery.setOnClickListener { requestIgnoreBatteryOptimizations() }
        binding.buttonOverlay.setOnClickListener { requestOverlay() }
        binding.buttonCallerCard.setOnClickListener { continueCallerCard() }
        binding.buttonUpdate.setOnClickListener { actionUpdate() }

        binding.buttonConnect.setOnClickListener { actionConnect() }

        // im10 · 「QR 찍기」 — 카메라 권한이 있으면 바로 찍고, 없으면 묻고 나서 찍는다
        binding.buttonScanQr.setOnClickListener { actionScanQr() }
        binding.buttonWebLink.setOnClickListener { actionWebLink() }

        binding.switchService.setOnCheckedChangeListener { _, isChecked ->
            if (muteSwitches) return@setOnCheckedChangeListener
            actionStart(isChecked)
        }

        binding.switchAutostart.setOnCheckedChangeListener { _, isChecked ->
            if (muteSwitches) return@setOnCheckedChangeListener
            settingsHelper.autostart = isChecked
        }
        binding.switchUseRemoteServer.setOnCheckedChangeListener { _, isChecked ->
            if (muteSwitches) return@setOnCheckedChangeListener
            if (isChecked != gatewaySettings.enabled) {
                restartRequiredNotification()
            }

            gatewaySettings.enabled = isChecked
            binding.layoutRemoteServer.isVisible = isChecked
            renderCards()
        }
        binding.switchUseLocalServer.setOnCheckedChangeListener { _, isChecked ->
            if (muteSwitches) return@setOnCheckedChangeListener
            if (isChecked != localServerSettings.enabled) {
                restartRequiredNotification()
            }

            localServerSettings.enabled = isChecked
            renderCards()
        }

        // ── 내 서버 등록 결과 ──
        viewLifecycleOwner.lifecycleScope.launch {
            events.collect<DeviceRegisteredEvent.Success> { event ->
                binding.textRemoteAddress.text = getString(R.string.address_is, event.server)
                binding.textRemoteUsername.text = event.login
                binding.textRemotePassword.text =
                    event.password ?: getString(R.string.password_hidden)
                binding.textRemoteDeviceId.text =
                    gatewaySettings.deviceId ?: getString(R.string.n_a)
                renderCards()
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            events.collect<DeviceRegisteredEvent.Failure> { event ->
                binding.textRemoteAddress.text = getString(R.string.address_is, event.server)
                binding.textRemoteUsername.text = getString(R.string.not_registered)
                binding.textRemotePassword.text = getString(R.string.n_a)
                binding.textRemoteDeviceId.text =
                    gatewaySettings.deviceId ?: getString(R.string.n_a)

                // 11-12 · 잠깐 뜨는 알림은 두 줄에서 잘려(«…») 이유를 끝까지 못 읽었다 → 이유별 창 + 그 자리에서 고치는 단추
                showFailure(event)
                setupStage = SETUP_NONE; batteryLeft = false   // 실패 창이 다음 걸음을 맡는다
                renderCards()
            }
        }
        // im16 · 연결되면 이어서 «전화 오면 누군지 보여 드릴까요?» (한 번만)
        viewLifecycleOwner.lifecycleScope.launch {
            events.collect<DeviceRegisteredEvent.Success> {
                setupStage = SETUP_NONE; batteryLeft = false
                if (isResumed) offerCallerCard()   // 배터리 창·브라우저가 앞에 있으면 돌아온 onResume 이 묻는다
            }
        }

        // ── 폰 안 서버 주소 — 서버가 켜지며 보내는 알림도 받지만, 그것에만 기대지 않는다(onResume 에서 직접 그림) ──
        viewLifecycleOwner.lifecycleScope.launch {
            events.collect<IPReceivedEvent> { event ->
                renderLocalServer(event.localIP, event.publicIP)
            }
        }

        stateLiveData.observe(viewLifecycleOwner) { running ->
            muteSwitches = true
            binding.switchService.isChecked = running
            muteSwitches = false
            binding.switchService.text = getString(
                if (running) R.string.im_sending_on else R.string.im_sending_off
            )
            renderStatusChip(running)
        }

        connectionService.status.observe(viewLifecycleOwner) { online ->
            binding.textConnectionStatus.isVisible = !online
            binding.textConnectionStatus.text =
                getString(R.string.internet_connection_unavailable)
        }

        // ── 최근 보낸 문자 3줄 + 오늘 숫자 (같은 신호로 갱신) ──
        messagesRepo.selectLastWithRecipients(RECENT_LIMIT).observe(viewLifecycleOwner) { list ->
            renderRecent(list.orEmpty())
            refreshCounters()
        }
    }

    override fun onResume() {
        super.onResume()
        // 설치 허용을 켜고 돌아왔으면 받아 둔 새 판을 바로 설치 화면으로
        pendingInstall?.let {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || requireContext().packageManager.canRequestPackageInstalls()) {
                pendingInstall = null
                startActivity(it)
            }
        }
        checkUpdate()

        muteSwitches = true
        binding.switchUseRemoteServer.isChecked = gatewaySettings.enabled
        binding.switchUseLocalServer.isChecked = localServerSettings.enabled
        binding.switchAutostart.isChecked = settingsHelper.autostart
        muteSwitches = false

        binding.layoutRemoteServer.isVisible = gatewaySettings.enabled
        binding.textConnectServer.text = shortServerName(gatewaySettings.serverUrl)
        binding.textRemoteAddress.text = shortServerName(gatewaySettings.serverUrl)

        renderMyNumber()
        renderCards()
        OverlayWatch.stop()   // 직접 뒤로 돌아왔으면 지켜보기는 그만
        // im14 · 고객 카드 설정 중 «다른 앱 위에 표시»에서 돌아왔으면 곧바로 시험 카드까지
        if (callerBackFromOverlay && callerCardStep() == 0) continueCallerCard()
        else if (callerBackFromOverlay && callerCardStep() != 0) callerBackFromOverlay = false   // 안 켜고 돌아옴 · 나중에 엉뚱한 때 시험 카드 X
        // im16 · 배터리 창에서 돌아왔으면 다음 걸음(연결)으로 · 거절했으면 흐름을 멈춘다(카드가 남는다)
        // (허락 창 결과 바로 뒤의 onResume 은 배터리 창이 아직 안 뜬 때라 건너뛴다 — 한 번 떠났다 온 뒤에만 잰다)
        if (setupStage == SETUP_BATTERY && batteryLeft) {
            batteryLeft = false
            if (isIgnoringBatteryOptimizations()) continueSetup() else setupStage = SETUP_NONE
        }
        // im16 · 이미 연결된 사람(새 판으로 올린 사람 포함)에게도 한 번 묻는다
        if (setupStage == SETUP_NONE && MainActivity.peekPendingConnectCode() == null) offerCallerCard()
        renderLocalServer()
        refreshCounters()

        consumeWebLinkCode()
        askNotifyLater()

        if (retryOnResume && ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            retryOnResume = false
            if (!gatewaySettings.privateToken.isNullOrBlank()) { gatewaySettings.enabled = true; requestPermissionsAndStart() }
        }
    }

    // ══════════ 그리기 ══════════

    /** 어떤 카드를 보일지 — im12 «한 번에 하나만» (박 대표 2026-10-12 「첫화면 더 심플하게 · 다른거 안헷갈리게」).
     *  준비 순서 = ① 문자 권한 → ② 배터리 최적화 제외 → ③ PC 와 연결. 연결 코드는 10분이면 만료되므로 맨 끝에 둔다
     *  (전엔 코드를 먼저 받고 권한·제한된 설정을 푸는 사이 만료돼 «코드 연결까지 못 간다»가 나왔다).
     *  준비가 끝나면 상태 카드(+ PC 전화 걸기가 꺼져 있으면 그 카드)만. 최근 문자는 아래 «문자» 탭에 있다.
     *  폰 안 서버만 쓰는 사람은 연결 단계를 건너뛴다(상태 카드가 켜고 끌 자리라 늘 보인다 — im7). */
    private fun renderCards() {
        val binding = _binding ?: return
        val registered = gatewaySettings.registrationInfo != null
        val usesLocal = localServerSettings.enabled
        val needPermission = !hasSendPermission()
        val needBattery = !isIgnoringBatteryOptimizations()
        val needConnect = !registered && !usesLocal

        val step = when {
            needPermission -> 1
            needBattery -> 2
            needConnect -> 3
            else -> 0
        }
        val ready = step == 0

        binding.textStep.isVisible = !ready
        if (!ready) binding.textStep.text = getString(R.string.im_step_of, step, SETUP_STEPS)

        binding.cardPermission.isVisible = step == 1
        binding.cardRestricted.isVisible = step == 1 && permissionBlockedOnce
        binding.cardBattery.isVisible = step == 2
        binding.cardConnect.isVisible = step == 3
        binding.cardStatus.isVisible = ready
        // im13 · 전화 오면 고객 카드 — 세 허락 중 빠진 게 있으면 [켜기] 하나로 차례로 연다(안드 10+ · 연결된 사람만)
        // im14 · 세 허락이 다 켜져도 시험 카드가 실제로 떴는지(testOk)까지 봐야 끝 — 허락이 반만 켜진 폰이 있었다(11-02 실측)
        val callerStep = callerCardStep()
        val testOk = callerTestOk()
        binding.cardCallerCard.isVisible = ready && registered && (callerStep != 0 || testOk != true)
        binding.textCallerCardSub.text = when {
            callerStep == 1 -> getString(R.string.im_caller_card_sub1)
            callerStep != 0 -> getString(R.string.im_caller_card_step, callerStep)
            testOk == false -> getString(R.string.im_caller_card_retry)
            else -> getString(R.string.im_caller_card_try)
        }
        binding.buttonCallerCard.text = getString(when {
            callerStep != 0 -> R.string.im_overlay_button
            testOk == false -> R.string.im_caller_card_retry_btn
            else -> R.string.im_caller_card_try_btn
        })
        // im11 · PC 「전화 걸기」 — 연결된 사람만 · «다른 앱 위에 표시»가 꺼져 있을 때만(고객 카드 카드가 같은 허락을 열고 있으면 숨는다)
        binding.cardOverlay.isVisible = ready && registered && !canDrawOverlays() && !binding.cardCallerCard.isVisible
        binding.cardLocalServer.isVisible = ready && usesLocal
        binding.cardRecent.isVisible = false
        binding.cardAdvanced.isVisible = showAdvanced
        binding.buttonAdvanced.text = getString(if (showAdvanced) R.string.im_advanced_hide else R.string.im_advanced_show)

        renderStatusChip(stateLiveData.value ?: false)
    }

    /**
     * 「폰 안 서버」 카드 — 아이디·비밀번호·기기 ID·포트는 설정값이라 바로 그리고, 주소만 폰에게 묻는다.
     * 왜 알림(IPReceivedEvent)에만 기대지 않나 — 「폰을 켤 때 함께 시작」이면 서버가 홈보다 먼저 켜져 알림을
     * 한 번 쏘고 끝나므로 홈은 영영 「…」였다(공기계 실측 2026-09-06). 알림이 오면 그 값으로 덮어쓴다.
     */
    private fun renderLocalServer(localIP: String? = null, publicIP: String? = null) {
        val binding = _binding ?: return
        if (!localServerSettings.enabled) return

        val port = localServerSettings.port
        binding.textLocalUsername.text = localServerSettings.username
        binding.textLocalPassword.text = localServerSettings.password
        binding.textLocalDeviceId.text = localServerSettings.deviceId ?: getString(R.string.n_a)

        if (localIP != null || publicIP != null) {
            binding.textLocalIP.text = localIP?.let { "$it:$port" } ?: getString(R.string.not_available)
            binding.textPublicIP.text = publicIP?.let { "$it:$port" } ?: getString(R.string.not_available)
            return
        }

        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val local = withContext(Dispatchers.IO) {
                runCatching { LocalIPProvider(appContext).getIP() }.getOrNull()
            }
            _binding?.textLocalIP?.text =
                local?.let { "$it:$port" } ?: appContext.getString(R.string.not_available)

            val outside = withContext(Dispatchers.IO) {
                runCatching { PublicIPProvider().getIP() }.getOrNull()
            }
            _binding?.textPublicIP?.text =
                outside?.let { "$it:$port" } ?: appContext.getString(R.string.not_available)
        }
    }

    private fun renderStatusChip(running: Boolean) {
        val binding = _binding ?: return
        val registered = gatewaySettings.registrationInfo != null

        val (label, bg, fg) = when {
            !registered -> Triple(
                R.string.im_state_disconnected, R.color.im_hold_bg, R.color.im_hold_fg
            )

            running -> Triple(R.string.im_state_connected, R.color.im_ok_bg, R.color.im_ok_fg)
            else -> Triple(R.string.im_state_off, R.color.im_warn_bg, R.color.im_warn_fg)
        }

        binding.chipStatus.text = getString(label)
        binding.chipStatus.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(requireContext(), bg))
        binding.chipStatus.setTextColor(ContextCompat.getColor(requireContext(), fg))
    }

    private fun renderMyNumber() {
        val binding = _binding ?: return
        val number = runCatching {
            SubscriptionsHelper.getActiveSimCards(requireContext())
                .firstOrNull { !it.phoneNumber.isNullOrBlank() }
                ?.phoneNumber
        }.getOrNull()

        binding.textMyNumber.text = number ?: getString(R.string.im_number_unknown)
    }

    /** 오늘 보낸 수 · 실패 수 — DB 조회라 IO 에서 센다 */
    private fun refreshCounters() {
        val limit = if (messagesSettings.limitEnabled) messagesSettings.limitValue else 0

        viewLifecycleOwner.lifecycleScope.launch {
            val since = startOfToday()
            val stats = withContext(Dispatchers.IO) {
                runCatching {
                    messagesRepo.countProcessedFrom(since) to messagesRepo.countFailedFrom(since)
                }.getOrNull()
            } ?: return@launch

            val binding = _binding ?: return@launch
            val sent = stats.first.count
            val failed = stats.second.count

            binding.textTodayCount.text = when {
                limit > 0 -> getString(R.string.im_today_of, sent, limit)
                else -> sent.toString()
            }
            binding.gaugeToday.isVisible = limit > 0
            binding.gaugeToday.progress = when {
                limit > 0 -> (sent * 100 / limit).coerceIn(0, 100)
                else -> 0
            }
            binding.textFailedCount.text = failed.toString()

            val last = stats.first.lastTimestamp
            val server = shortServerName(gatewaySettings.serverUrl)
            binding.textLastSent.text = when {
                last > 0 -> getString(R.string.im_last_sent, timeText(last)) + " · " + server
                else -> server
            }
        }
    }

    private fun renderRecent(list: List<MessageWithRecipients>) {
        val binding = _binding ?: return
        val container = binding.containerRecent
        container.removeAllViews()

        val rows = list.take(RECENT_LIMIT)
        binding.textRecentEmpty.isVisible = rows.isEmpty()

        val inflater = LayoutInflater.from(requireContext())
        rows.forEach { item ->
            val row = ItemImRecentBinding.inflate(inflater, container, false)
            row.textRecentPhone.text = item.recipients.firstOrNull()?.phoneNumber
                ?: getString(R.string.n_a)
            row.textRecentTime.text = timeText(item.message.processedAt ?: item.message.createdAt)

            val state = item.state
            row.chipRecentState.text = getString(stateLabel(state))
            val colors = stateColors(state)
            row.chipRecentState.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(requireContext(), colors.first))
            row.chipRecentState.setTextColor(
                ContextCompat.getColor(requireContext(), colors.second)
            )

            container.addView(row.root)
        }
    }

    private fun stateLabel(state: ProcessingState): Int = when (state) {
        ProcessingState.Delivered -> R.string.im_state_delivered
        ProcessingState.Sent, ProcessingState.Processed -> R.string.im_state_sent
        ProcessingState.Failed -> R.string.im_state_failed
        ProcessingState.Cancelled, ProcessingState.Cancelling -> R.string.im_state_cancelled
        ProcessingState.Pending -> R.string.im_state_pending
    }

    private fun stateColors(state: ProcessingState): Pair<Int, Int> = when (state) {
        ProcessingState.Delivered -> R.color.im_ok_bg to R.color.im_ok_fg
        ProcessingState.Sent, ProcessingState.Processed -> R.color.im_blue_tint to R.color.im_on_tint
        ProcessingState.Failed -> R.color.im_danger_bg to R.color.im_danger_fg
        else -> R.color.im_hold_bg to R.color.im_hold_fg
    }

    // ══════════ 동작 ══════════

    /** 「인슈어메이트로 연결하기」 — 폰 인터넷에 sms-connect.html 을 연다. 그 화면이 로그인 확인 → 연결 코드를 받아
     *  코드를 실어 이 앱을 다시 켠다(MainActivity → onResume 의 takePendingConnectCode). PC 도 코드 붙여 넣기도 필요 없다 (박 대표 2026-10-13) */
    private fun actionWebLink() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(WEB_LINK_URL)))
        } catch (e: Exception) {
            Toast.makeText(requireContext(), getString(R.string.im_web_link_no_browser), Toast.LENGTH_LONG).show()
        }
    }

    /** im17 · 설치 안내의 [앱 받기]가 복사해 둔 연결 주소로 저절로 연결한다 — «열기»를 눌러도 «완료» 뒤 돌아가도 같은 끝.
     *  복사된 글자는 창에 초점이 있을 때만 읽힌다(안드 10+) → 초점 신호에서 부른다.
     *  아직 연결 안 된 폰 · 방금 복사한 것 · 한 번만. 글자를 읽기 전에 복사 시각부터 본다(읽으면 폰이 «붙여넣음»을 띄운다). */
    private fun consumeClipboardCode() {
        if (_binding == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (gatewaySettings.registrationInfo != null || localServerSettings.enabled) return   // 앞 코드가 만료로 실패했어도 새로 복사한 것은 받는다
        if (MainActivity.peekPendingConnectCode() != null) return
        val cb = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val at = cb.primaryClipDescription?.timestamp ?: return
        // 연결을 시작한 뒤로는 그 전에 복사한 것을 안 읽는다 — 다른 길(단추·QR)로 받은 새 코드를 옛 코드가 덮지 않게
        if (at == clipSeenAt || !ClipCode.fresh(at, System.currentTimeMillis(), prefs().getLong(LINK_AT, 0L))) return
        clipSeenAt = at
        val code = ClipCode.from(cb.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) runCatching { cb.clearPrimaryClip() }   // 한 번 쓴 코드는 남기지 않는다
        binding.editConnectCode.setText(code)
        setupStage = SETUP_PERMISSION
        actionConnect()
    }

    private fun prefs() = requireContext().getSharedPreferences(CALLER_PREFS, Context.MODE_PRIVATE)
    private var clipSeenAt = 0L
    private val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { if (it && isResumed) consumeClipboardCode() }

    /** 인터넷에서 넘겨받은 코드가 있으면 칸에 채우고 바로 연결 — QR 을 찍었을 때와 같은 길 */
    private fun consumeWebLinkCode() {
        val raw = MainActivity.takePendingConnectCode() ?: return
        val code = connectCodeFrom(raw)
        if (code == null) {
            Toast.makeText(requireContext(), getString(R.string.im_scan_not_code), Toast.LENGTH_LONG).show()
            return
        }
        binding.editConnectCode.setText(code)
        setupStage = SETUP_PERMISSION   // 코드로 들어와도 허락 → 배터리까지 이어서
        actionConnect()
    }

    /** im16 · 한 번에 켜기 — 허락 다음 걸음을 저절로 연다: 배터리 창 → (코드 없으면) 연결 화면.
     *  연결이 되면 DeviceRegisteredEvent.Success 가 전화 카드 묻기로 잇는다 */
    private fun continueSetup() {
        if (_binding == null) return
        when {
            !hasSendPermission() -> setupStage = SETUP_NONE
            !isIgnoringBatteryOptimizations() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                setupStage = SETUP_BATTERY
                batteryLeft = false
                requestIgnoreBatteryOptimizations()
            }
            gatewaySettings.registrationInfo == null && !localServerSettings.enabled &&
                gatewaySettings.privateToken.isNullOrBlank() -> {
                setupStage = SETUP_NONE
                actionWebLink()   // 로그인 확인 → 코드를 실어 이 앱으로 돌아온다
            }
            else -> setupStage = SETUP_NONE   // 연결은 이미 진행 중 · 끝나면 Success 가 잇는다
        }
    }

    /** im16 · «전화 오면 누군지 보여 드릴까요?» — 연결된 폰 · 안드 10+ · 아직 안 켠 사람에게 한 번만 */
    private fun offerCallerCard() {
        if (_binding == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (gatewaySettings.registrationInfo == null) return
        if (callerCardStep() == 0) return   // 이미 켠 사람(옛 판에서 켬 포함)은 묻지 않는다 · 카드가 시험을 맡는다
        val p = requireContext().getSharedPreferences(CALLER_PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean(CALLER_OFFERED, false)) return
        if (noticeDialog?.isShowing == true) return
        p.edit().putBoolean(CALLER_OFFERED, true).apply()
        showNotice(
            "caller_offer", getString(R.string.im_caller_offer_title), getString(R.string.im_caller_offer_body),
            getString(R.string.im_caller_offer_ok), { continueCallerCard() },
            getString(R.string.im_caller_offer_later),
            icon = R.drawable.ic_im_phone, calm = true,
        )
    }

    /** im16 · 설정 «다른 앱 위에 표시»는 안드 11+ 에서 우리 앱이 아니라 «전체 목록»으로 열린다(S20U 실측 11-13)
     *  → 실제 화면 그림으로 어느 줄을 켜는지 먼저 보여 주고, 켜는 순간 이 앱으로 저절로 돌아온다 */
    private fun guideOverlay() {
        // 이미 켜졌는데 카드가 안 뜬 폰(허락 반만 켜짐 · 11-02 실측) = «껐다 켜기» · 그때는 지켜보기를 안 한다(바로 끌려 돌아온다)
        val retry = canDrawOverlays()
        showNotice(
            "overlay_guide", getString(R.string.im_overlay_guide_title),
            getString(if (retry) R.string.im_overlay_guide_retry else R.string.im_overlay_guide_body),
            getString(R.string.im_overlay_guide_ok), {
                callerBackFromOverlay = true
                requestOverlay()
                if (!retry) OverlayWatch.start(requireContext().applicationContext)
            },
            image = R.drawable.im_guide_overlay, calm = true,
        )
    }

    /** 「QR 찍기」 — PC 「폰 연결하기」의 QR(코드가 실린 설치 주소 · /sms?c=코드)을 카메라로 읽어 코드를 채우고 바로 연결한다 (im10 · 박 대표 2026-09-21) */
    private fun actionScanQr() {
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermissionRequest.launch(Manifest.permission.CAMERA)
            return
        }
        launchScanner()
    }

    private fun launchScanner() {
        val options = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(getString(R.string.im_scan_prompt))
            .setBeepEnabled(false)
            .setOrientationLocked(false)
        scanLauncher.launch(options)
    }

    // im13 · 고객 카드 허락 — 하나 받고 돌아오면 다음 것을 곧바로 연다(사용자는 [켜기] 한 번 + 시스템 창 «허용»만)
    private val callerRoleRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (callerCardStep() == 2) continueCallerCard() else renderCards()
    }
    private val contactsPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) continueCallerCard() else renderCards()
    }

    /** 0 = 다 켜짐(또는 안드 10 미만이라 해당 없음) · 1 = 전화 걸러내기 앱 · 2 = 연락처 · 3 = 다른 앱 위에 표시 */
    private fun callerCardStep(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        val ctx = requireContext()
        val role = ctx.getSystemService(android.app.role.RoleManager::class.java)
        return when {
            role != null && role.isRoleAvailable(android.app.role.RoleManager.ROLE_CALL_SCREENING) &&
                !role.isRoleHeld(android.app.role.RoleManager.ROLE_CALL_SCREENING) -> 1
            // 연락처 허락이 없으면 안드로이드가 «연락처에 저장된 번호»의 전화를 우리에게 넘기지 않는다
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED -> 2
            !canDrawOverlays() -> 3
            else -> 0
        }
    }

    private fun continueCallerCard() {
        if (_binding == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        when (callerCardStep()) {
            1 -> {
                val role = requireContext().getSystemService(android.app.role.RoleManager::class.java)
                callerRoleRequest.launch(role.createRequestRoleIntent(android.app.role.RoleManager.ROLE_CALL_SCREENING))
            }
            2 -> contactsPermissionRequest.launch(Manifest.permission.READ_CONTACTS)
            3 -> guideOverlay()
            else -> {
                val ctx = requireContext()
                CallerCardPass.refresh(ctx)
                // 시험에 실패한 뒤 누른 [다시 켜기] = 스위치 화면을 다시 연다 · 돌아오면 onResume 이 시험을 한 번 더 한다
                if (callerTestOk() == false && !callerBackFromOverlay) {
                    guideOverlay()
                    return
                }
                callerBackFromOverlay = false
                val ok = CallerCardOverlay.showTest(ctx)
                ctx.getSharedPreferences(CALLER_PREFS, Context.MODE_PRIVATE).edit().putBoolean(CALLER_TEST_OK, ok).apply()
                if (ok) Toast.makeText(ctx, R.string.im_caller_card_ok, Toast.LENGTH_LONG).show()
                renderCards()
            }
        }
    }

    /** null = 아직 시험 안 함 · true = 시험 카드가 떴다 · false = 안 떴다 */
    private fun callerTestOk(): Boolean? {
        val p = requireContext().getSharedPreferences(CALLER_PREFS, Context.MODE_PRIVATE)
        return if (p.contains(CALLER_TEST_OK)) p.getBoolean(CALLER_TEST_OK, false) else null
    }

    private var callerBackFromOverlay = false
    private var setupStage = SETUP_NONE
    private var batteryLeft = false

    override fun onPause() {
        super.onPause()
        if (setupStage == SETUP_BATTERY) batteryLeft = true
    }

    // im13 · 앱 안 업데이트 — 새 판이면 맨 위 카드 · [업데이트] → (처음 한 번 설치 허용) → 받기·지문 대조 → 설치 화면
    private var updateInfo: AppUpdate.Info? = null
    private var updateBusy = false
    private var pendingInstall: Intent? = null

    private fun checkUpdate() {
        val app = requireContext().applicationContext
        thread(name = "im-update-check") {
            val whatsNew = AppUpdate.takeWhatsNew(app)   // 판 정보를 새로 받기 전에 — 받은 판의 «바뀐 것»
            val info = AppUpdate.check(app)
            if (info == null && pendingInstall == null) AppUpdate.cleanup(app)   // 이미 새 판 = 받아 둔 파일 치우기
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                updateInfo = info
                b.cardUpdate.isVisible = info != null
                if (info != null) b.textUpdateSub.text = (listOf(getString(R.string.im_update_sub, "v" + info.versionName)) +
                    info.notes.map { "· $it" }).joinToString("\n")
                if (whatsNew.isNotEmpty()) {
                    androidx.appcompat.app.AlertDialog.Builder(requireContext())
                        .setTitle(R.string.im_update_whatsnew_title)
                        .setMessage(whatsNew.joinToString("\n") { "· $it" })
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    private fun actionUpdate() {
        val info = updateInfo ?: return
        if (updateBusy) return
        val ctx = requireContext()
        // 먼저 받고 지문·서명을 본 뒤에 설치 허락을 묻는다 — 허락이 없으면 안내 한 줄 + 돌아오면 저절로 설치 화면(아래)
        updateBusy = true
        binding.buttonUpdate.isEnabled = false
        binding.buttonUpdate.text = getString(R.string.im_update_busy)
        val app = ctx.applicationContext
        thread(name = "im-update-get") {
            val intent = AppUpdate.download(app, info)
            activity?.runOnUiThread {
                updateBusy = false
                // 받는 사이 홈을 떠났으면 버리지 않고 두었다가 돌아올 때(onResume) 연다
                val b = _binding ?: run { if (intent != null) pendingInstall = intent; return@runOnUiThread }
                b.buttonUpdate.isEnabled = true
                b.buttonUpdate.text = getString(R.string.im_update_button)
                if (intent == null) {
                    Toast.makeText(app, getString(R.string.im_update_failed), Toast.LENGTH_LONG).show()
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !app.packageManager.canRequestPackageInstalls()) {
                    // 처음 한 번 — 삼성은 앱 목록 전체를 연다(10-18 공기계). 무엇을 켤지 먼저 한 줄로 알려 주고,
                    // 켜고 돌아오면(onResume) 다시 누르지 않아도 설치 화면을 연다
                    pendingInstall = intent
                    androidx.appcompat.app.AlertDialog.Builder(requireContext())
                        .setTitle(R.string.im_update_allow_title)
                        .setMessage(R.string.im_update_allow_body)
                        .setPositiveButton(R.string.im_update_allow_ok) { _, _ ->
                            startActivity(android.content.Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    startActivity(intent)
                }
            }
        }
    }

    private val cameraPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchScanner()
        else Toast.makeText(requireContext(), getString(R.string.im_scan_camera_denied), Toast.LENGTH_LONG).show()
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult   // 뒤로 가기 = 아무 일 없음
        val code = connectCodeFrom(raw)
        if (code == null) {
            Toast.makeText(requireContext(), getString(R.string.im_scan_not_code), Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        binding.editConnectCode.setText(code)
        actionConnect()   // 찍자마자 연결(박 대표 「바로 될 수 있게」) — 실패하면 기존 흐름이 그 이유를 말한다
    }

    /** QR 안의 글자에서 연결 코드만 — 설치 주소(`…/sms?c=코드&e=…`)면 c 값, 코드만 찍힌 QR 이면 그 글자. 12자 영숫자(대시는 무시)가 아니면 null */
    private fun connectCodeFrom(raw: String): String? {
        val text = raw.trim()
        val fromUrl = runCatching {
            val uri = Uri.parse(text)
            if (uri.host?.endsWith("insuremate.co.kr") == true) uri.getQueryParameter("c") else null
        }.getOrNull()
        val candidate = (fromUrl ?: text).uppercase().replace("-", "").trim()   // 코드가 IM 으로 시작할 수도 있어 앞글자를 떼지 않는다
        return candidate.takeIf { Regex("^[A-Z0-9]{12}$").matches(it) }
    }

    /** 「연결하기」 — 연결 코드를 저장하고 내 서버를 켠 뒤 등록을 시작한다 */
    private fun actionConnect() {
        prefs().edit().putLong(LINK_AT, System.currentTimeMillis()).apply()
        val code = binding.editConnectCode.text?.toString()?.trim().orEmpty()
        if (code.isEmpty()) {
            binding.layoutConnectCode.error = getString(R.string.im_connect_code_required)
            return
        }
        binding.layoutConnectCode.error = null

        gatewaySettings.privateToken = code
        gatewaySettings.enabled = true
        // im12 · 「폰을 켤 때 함께 시작」을 저절로 켠다 — 설치 안내에서 따로 켜라던 걸음을 없앤다(고급 카드에서 끌 수 있다)
        settingsHelper.autostart = true

        muteSwitches = true
        binding.switchUseRemoteServer.isChecked = true
        binding.switchAutostart.isChecked = true
        muteSwitches = false
        binding.layoutRemoteServer.isVisible = true

        requestPermissionsAndStart()

        // 11-12 · 인터넷이 없으면 등록이 조용히 기다려서(실패가 안 생김) 사람은 «연결 전»만 보고 이유를 몰랐다(비행기 모드 실측)
        //   → 누른 그 자리에서 알린다. 인터넷이 돌아오면 등록은 저절로 이어진다
        val cm = requireContext().getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val online = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (!online) showFailure(DeviceRegisteredEvent.Failure("", "", "network"))
    }

    private fun actionStart(start: Boolean) {
        if (start) {
            if (gatewaySettings.enabled && gatewaySettings.registrationInfo == null) {
                cloudFirstStart()
                return
            }

            requestPermissionsAndStart()
        } else {
            stop()
        }
    }

    private fun cloudFirstStart() {
        FirstStartDialogFragment.newInstance()
            .show(parentFragmentManager, "signin")
    }

    private fun stop() {
        orchestratorSvc.stop(requireContext())
    }

    private fun start() {
        orchestratorSvc.start(requireContext().applicationContext, false)
    }

    private fun hasSendPermission(): Boolean = ContextCompat.checkSelfPermission(
        requireContext(), Manifest.permission.SEND_SMS
    ) == PackageManager.PERMISSION_GRANTED

    /** 배터리 최적화 제외 — 설정 화면(SettingsFragment)과 같은 시스템 창을 홈에서 바로 연다.
     *  돌아오면 onResume → renderCards 가 다시 재서 카드가 사라진다. */
    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = requireContext().getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(requireContext().packageName)
    }

    /** im12 · «앱 설정 열기» — 이 앱의 «앱 정보» 화면. 인터넷으로 받은 앱은 문자 권한 «허용»이 막히는데(제한된 설정),
     *  그걸 푸는 «제한된 설정 허용»이 이 화면 오른쪽 위 ⋮ 안에 있다. 돌아오면 onResume 이 다시 재서 다음 단계로 간다 */
    private fun openAppDetails() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${requireContext().packageName}"))
        )
    }

    private fun canDrawOverlays(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(requireContext())

    /** 설정 «다른 앱 위에 표시» 화면으로 — 켜고 돌아오면 onResume 에서 카드가 숨는다 */
    private fun requestOverlay() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${requireContext().packageName}"))
        )
    }

    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Toast.makeText(
                requireContext(),
                getString(R.string.battery_optimization_is_not_supported_on_this_device),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (isIgnoringBatteryOptimizations()) {
            Toast.makeText(
                requireContext(),
                getString(R.string.battery_optimization_already_disabled),
                Toast.LENGTH_SHORT
            ).show()
            renderCards()
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        intent.data = Uri.parse("package:${requireContext().packageName}")
        startActivity(intent)
    }

    /** im17 · 알림 허락 — 문자를 보내는 데는 없어도 된다. 연결을 끝낸 그 자리가 아니라 다음에 앱을 열었을 때 한 번만 묻는다 */
    private fun askNotifyLater() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || gatewaySettings.registrationInfo == null) { sawUnlinked = true; return }
        if (sawUnlinked || setupStage != SETUP_NONE || noticeDialog?.isShowing == true) return
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (prefs().getBoolean(NOTIFY_ASKED, false)) return
        notifyRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private var sawUnlinked = false   // 이번에 앱을 연 동안 연결 전 화면을 봤나 — 봤으면 이번엔 묻지 않는다
    // 다른 허락 창과 겹치면 안드로이드가 묻지도 않고 false 를 준다 → 허락했거나 정말 거절한 때만 «물었다»로 적는다
    private val notifyRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (granted || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) prefs().edit().putBoolean(NOTIFY_ASKED, true).apply()
    }

    /** 연결된 뒤 앱을 한 번 떠났으면 다음에 돌아올 때 알림을 물어도 된다(뒤로 가기로는 첫 화면이 안 닫힌다 · 안드 12+) */
    override fun onStop() {
        super.onStop()
        if (gatewaySettings.registrationInfo != null) sawUnlinked = false
    }

    private fun requestPermissionsAndStart() {
        val permissionsRequired =
            // 11-12 · 문자 읽기·받기는 묻지 않는다(매니페스트에서 뺐다 · 구글 «앱 차단됨» 피하기)
            listOf(
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.SEND_SMS,
                Manifest.permission.READ_PHONE_NUMBERS.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU },
                // im17 · 알림은 처음에 묻지 않는다(허용 4 → 3) — 연결된 뒤 다시 열었을 때 한 번(askNotifyLater)
            )
                .filterNotNull()
                .filter {
                    ContextCompat.checkSelfPermission(
                        requireContext(),
                        it
                    ) != PackageManager.PERMISSION_GRANTED
                }

        if (permissionsRequired.isEmpty()) {
            start()
            renderCards()
            renderMyNumber()
            if (setupStage == SETUP_PERMISSION) continueSetup()
            return
        }

        permissionsRequest.launch(permissionsRequired.toTypedArray())
    }

    private fun restartRequiredNotification() {
        if (this.stateLiveData.value != true) {
            return
        }

        Toast.makeText(
            requireContext(),
            getString(R.string.to_apply_the_changes_restart_the_app_using_the_button_below),
            Toast.LENGTH_SHORT
        ).show()
    }

    /** 안내 창 — 홈 카드와 같은 모양(dialog_im_notice) · 닫을 때까지 남는다 · 한 번에 하나만(저절로 다시 하기가 창을 쌓지 않게) */
    private var noticeDialog: androidx.appcompat.app.AlertDialog? = null
    private var retryOnResume = false   // 앱 설정에서 전화 권한을 켜고 돌아오면 같은 코드로 다시 연결
    private var noticeWhy: String? = null

    private fun showNotice(
        why: String?, title: String, body: String,
        primary: String, onPrimary: () -> Unit,
        second: String = getString(R.string.im_notice_close), onSecond: (() -> Unit)? = null,
        danger: Boolean = false, nums: Pair<String, String>? = null,
        icon: Int? = null, image: Int? = null, calm: Boolean = false,   // im16 · 묻기·안내 창 = 파란 칩 + 실제 화면 그림
    ) {
        if (noticeDialog?.isShowing == true) {
            if (noticeWhy == why) return
            noticeDialog?.dismiss()
        }
        val view = layoutInflater.inflate(R.layout.dialog_im_notice, null)
        view.findViewById<android.widget.TextView>(R.id.textNoticeTitle).text = title
        view.findViewById<android.widget.TextView>(R.id.textNoticeBody).text = body
        view.findViewById<android.widget.ImageView>(R.id.iconNotice).apply {
            backgroundTintList = ContextCompat.getColorStateList(requireContext(),
                if (danger) R.color.im_danger_bg else if (calm) R.color.im_blue_tint else R.color.im_warn_bg)
            imageTintList = ContextCompat.getColorStateList(requireContext(),
                if (danger) R.color.im_danger_fg else if (calm) R.color.im_on_tint else R.color.im_warn_fg)
            icon?.let { setImageResource(it) }
        }
        image?.let {
            view.findViewById<android.widget.ImageView>(R.id.imageNotice).apply { setImageResource(it); isVisible = true }
        }
        nums?.let { (phone, account) ->
            view.findViewById<View>(R.id.layoutNoticeNums).isVisible = true
            view.findViewById<android.widget.TextView>(R.id.textNoticePhone).text = getString(R.string.im_fail_phone_label, phone)
            view.findViewById<android.widget.TextView>(R.id.textNoticeAccount).text = getString(R.string.im_fail_account_label, account)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(requireContext()).setView(view).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)   // 창 기본 네모 바탕을 빼야 카드의 둥근 모서리가 보인다
        view.findViewById<android.widget.Button>(R.id.buttonNoticeOk).apply {
            text = primary
            setOnClickListener { dialog.dismiss(); onPrimary() }
        }
        view.findViewById<android.widget.Button>(R.id.buttonNoticeSecond).apply {
            text = second
            setOnClickListener { dialog.dismiss(); onSecond?.invoke() }
        }
        noticeDialog = dialog; noticeWhy = why
        dialog.show()
    }

    /** 실패 이유별 창 8가지(시안 claude.ai/artifact/NGxk7aEznY5GGmoMfH5H78 · 박 대표 11-12 «좋아 · 글이 길어지는 건 줄바꿈») */
    private fun showFailure(e: DeviceRegisteredEvent.Failure) {
        val retry = {   // 403 은 코드가 살아 있다(GatewayService 가 남겨 둠) → 같은 코드로 · 없으면 새 코드 받으러
            if (gatewaySettings.privateToken.isNullOrBlank()) actionWebLink()
            else { gatewaySettings.enabled = true; requestPermissionsAndStart() }
        }
        val openUrl = { url: String ->
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            catch (x: Exception) { Toast.makeText(requireContext(), getString(R.string.im_web_link_no_browser), Toast.LENGTH_LONG).show() }
        }
        val openSettings = { action: String ->
            try { startActivity(Intent(action)) } catch (x: Exception) { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
        }
        val s = { id: Int -> getString(id) }
        when (e.why) {
            "no_code", "no_such_code", "already_used", "revoked", "expired", "too_many_attempts", "no_uid" ->
                showNotice(e.why, s(R.string.im_fail_code_title), s(R.string.im_fail_code_body), s(R.string.im_fail_code_btn), { actionWebLink() })
            "sim_number_unreadable" ->
                if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                    // «허용 안함»을 한 번 누르면 안드로이드가 다시 묻지 않는다(공기계 실측) → 그땐 앱 설정 권한 화면을 열고, 돌아오면 저절로 다시 연결
                    if (shouldShowRequestPermissionRationale(Manifest.permission.READ_PHONE_STATE))
                        showNotice("perm", s(R.string.im_fail_perm_title), s(R.string.im_fail_perm_body), s(R.string.im_fail_perm_btn), retry)
                    else
                        showNotice("perm", s(R.string.im_fail_perm_title), s(R.string.im_fail_perm_body_settings), s(R.string.im_fail_perm_btn),
                            { retryOnResume = true; openAppDetails() })
                } else
                    showNotice(e.why, s(R.string.im_fail_nosim_title), s(R.string.im_fail_nosim_body), s(R.string.im_notice_retry), retry, danger = true)
            "sim_mismatch" ->
                showNotice(e.why, s(R.string.im_fail_mismatch_title), s(R.string.im_fail_mismatch_body), s(R.string.im_fail_mismatch_btn),
                    { openUrl(SETUP_ACCT_URL) }, s(R.string.im_notice_retry), retry, danger = true,
                    nums = if (e.phoneLast4 != null && e.accountLast4 != null) e.phoneLast4 to e.accountLast4 else null)
            "user_has_no_phone" ->
                showNotice(e.why, s(R.string.im_fail_nophone_title), s(R.string.im_fail_nophone_body), s(R.string.im_fail_nophone_btn),
                    { openUrl(SETUP_ACCT_URL) }, s(R.string.im_notice_retry), retry)
            "network" ->
                showNotice(e.why, s(R.string.im_fail_net_title), s(R.string.im_fail_net_body), s(R.string.im_fail_net_btn),
                    { openSettings(Settings.ACTION_WIFI_SETTINGS) }, s(R.string.im_notice_retry), retry)
            "ip_blocked" ->
                showNotice(e.why, s(R.string.im_fail_ip_title), s(R.string.im_fail_ip_body), s(R.string.im_fail_ip_btn),
                    { openSettings(Settings.ACTION_DATA_USAGE_SETTINGS) }, s(R.string.im_fail_code_btn), { actionWebLink() })
            "server" ->
                showNotice(e.why, s(R.string.im_fail_server_title), s(R.string.im_fail_server_body), s(R.string.im_notice_retry), retry)
            else ->   // 이름표를 모르는 실패(옛 대리 등) — 서버 문장 그대로 + 다시 연결
                showNotice(e.why, s(R.string.im_connect_failed_title), e.reason, s(R.string.im_notice_retry), retry)
        }
    }

    private fun toastRegisterFailed(th: Throwable) {
        Toast.makeText(
            requireContext(),
            getString(R.string.failed_to_register_device, th.message ?: ""),
            Toast.LENGTH_LONG
        ).show()
    }

    private val permissionsRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.all { it }) {
            Log.d(javaClass.name, "Permissions granted")
        }

        // im12 · 문자 권한이 막혔으면(새 폰은 인터넷으로 받은 앱을 «제한된 설정»으로 막는다) 앱 설정을 바로 연다 —
        // 그 화면 오른쪽 위 ⋮ 에 «제한된 설정 허용»이 있다. 돌아오면 onResume 이 다시 재서 «권한 켜기»가 남는다 (박 대표 10-12 「앱설정열기 되도록」)
        if (result[Manifest.permission.SEND_SMS] == false && _binding != null) {
            permissionBlockedOnce = true
            Toast.makeText(requireContext(), getString(R.string.im_restricted_toast), Toast.LENGTH_LONG).show()
            openAppDetails()
        }

        start()
        if (_binding != null) {
            renderCards()
            renderMyNumber()
            if (setupStage == SETUP_PERMISSION) {
                if (result[Manifest.permission.SEND_SMS] == false) setupStage = SETUP_NONE else continueSetup()
            }
        }
    }

    private val stateLiveData by lazy {
        object : MediatorLiveData<Boolean>() {
            private var gatewayStatus = false
            private var localServerStatus = false

            init {
                addSource(gatewaySvc.isActiveLiveData(requireContext())) {
                    gatewayStatus = it

                    value = gatewayStatus || localServerStatus
                }
                addSource(localServerSvc.isActiveLiveData(requireContext())) {
                    localServerStatus = it

                    value = gatewayStatus || localServerStatus
                }
            }
        }
    }

    // ══════════ 잔손 ══════════

    /** https://sms.insuremate.co.kr/api/mobile/v1 → sms.insuremate.co.kr */
    private fun shortServerName(url: String): String = runCatching {
        java.net.URI(url).host ?: url
    }.getOrDefault(url)

    private fun startOfToday(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun timeText(timestamp: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestamp))

    override fun onDestroyView() {
        view?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val RECENT_LIMIT = 3
        private const val SETUP_STEPS = 3
        private const val CALLER_PREFS = "im_caller_card"
        private const val CALLER_TEST_OK = "testOk"
        private const val CALLER_OFFERED = "offered"
        private const val NOTIFY_ASKED = "notify_asked"
        private const val LINK_AT = "link_started_at"
        // im16 · 한 번에 켜기 — 지금 어느 창을 기다리나
        private const val SETUP_NONE = 0
        private const val SETUP_PERMISSION = 1
        private const val SETUP_BATTERY = 2
        private const val WEB_LINK_URL = "https://insuremate.co.kr/sms-connect.html"
        private const val SETUP_ACCT_URL = "https://insuremate.co.kr/setup.html?tab=acct"   // 내 설정 › 계정 = 인증 숫자로 번호 바꾸는 곳

        @JvmStatic
        fun newInstance() = HomeFragment()
    }
}
