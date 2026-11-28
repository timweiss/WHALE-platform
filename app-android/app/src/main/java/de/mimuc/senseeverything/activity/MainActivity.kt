package de.mimuc.senseeverything.activity

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.application
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import de.mimuc.senseeverything.R
import de.mimuc.senseeverything.activity.esm.QuestionnaireActivity
import de.mimuc.senseeverything.activity.onboarding.Onboarding
import de.mimuc.senseeverything.activity.onboarding.OnboardingStep
import de.mimuc.senseeverything.activity.onboarding.startedButIncomplete
import de.mimuc.senseeverything.activity.settings.StudyInfo
import de.mimuc.senseeverything.activity.studyLifecycleScreens.ActiveStudyScreen
import de.mimuc.senseeverything.activity.studyLifecycleScreens.LoadingScreen
import de.mimuc.senseeverything.activity.studyLifecycleScreens.NotEnrolledScreen
import de.mimuc.senseeverything.activity.studyLifecycleScreens.StudyCancelledScreen
import de.mimuc.senseeverything.activity.studyLifecycleScreens.StudyEndedScreen
import de.mimuc.senseeverything.activity.ui.theme.AppandroidTheme
import de.mimuc.senseeverything.api.ApiClient
import de.mimuc.senseeverything.api.loadStudy
import de.mimuc.senseeverything.api.model.Study
import de.mimuc.senseeverything.api.model.ema.QuestionnaireTrigger
import de.mimuc.senseeverything.api.model.ema.fullQuestionnaireJson
import de.mimuc.senseeverything.contentextraction.FLAG_EXTRACTION_HANDLED
import de.mimuc.senseeverything.contentextraction.SENSOR_CONTENT_EXTRACTION
import de.mimuc.senseeverything.contentextraction.SENSOR_CONTENT_EXTRACTION_RUN
import de.mimuc.senseeverything.data.DataStoreManager
import de.mimuc.senseeverything.data.StudyRepository
import de.mimuc.senseeverything.sensor.implementation.UITreeSensor
import de.mimuc.senseeverything.data.StudyState
import de.mimuc.senseeverything.db.AppDatabase
import de.mimuc.senseeverything.db.models.PendingQuestionnaire
import de.mimuc.senseeverything.db.models.QuestionnaireInboxItem
import de.mimuc.senseeverything.db.models.toInboxItem
import de.mimuc.senseeverything.db.models.validDistance
import de.mimuc.senseeverything.helpers.LogServiceHelper
import de.mimuc.senseeverything.helpers.isServiceRunning
import de.mimuc.senseeverything.permissions.PermissionManager
import de.mimuc.senseeverything.service.LogService
import de.mimuc.senseeverything.workers.StaleUnsyncedSensorReadingsCheckWorker
import de.mimuc.senseeverything.workers.UploadWorkTag
import de.mimuc.senseeverything.workers.enqueueSingleSensorReadingsUploadWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AppandroidTheme {
                StudyHome()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // a visible screen is when Android lets the sensing service (re)gain the microphone
        LogServiceHelper.ensureMicrophone(applicationContext)
    }
}

@HiltViewModel
class StudyHomeViewModel @Inject constructor(
    application: Application,
    private val dataStoreManager: DataStoreManager,
    private val database: AppDatabase,
    private val studyRepository: StudyRepository
) : AndroidViewModel(application) {
    private val _isEnrolled = MutableStateFlow(false)
    val isEnrolled: StateFlow<Boolean> get() = _isEnrolled

    private val _isStudyRunning = MutableStateFlow(false)
    val isStudyRunning: StateFlow<Boolean> get() = _isStudyRunning

    val isStudyPaused = dataStoreManager.studyPausedFlow.stateIn(viewModelScope, SharingStarted.Lazily, false)

    private val _currentDay = MutableStateFlow(0)
    val currentDay: StateFlow<Int> get() = _currentDay

    private val _study = MutableStateFlow(Study.empty)
    val study: StateFlow<Study> get() = _study

    val onboardingStepFlow = dataStoreManager.onboardingStepFlow.stateIn(viewModelScope, SharingStarted.Lazily, OnboardingStep.WELCOME)
    val studyStateFlow = dataStoreManager.studyStateFlow.stateIn(viewModelScope, SharingStarted.Lazily, StudyState.LOADING)

    private val _pendingQuestionnairesTimestamp = MutableStateFlow(System.currentTimeMillis())

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val pendingQuestionnairesFlow: StateFlow<List<PendingQuestionnaire>> =
        _pendingQuestionnairesTimestamp
            .flatMapLatest { timestamp ->
                database.pendingQuestionnaireDao().getAllNotExpiredFlow(timestamp)
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _hasPermissionIssues = MutableStateFlow(false)
    val hasPermissionIssues: StateFlow<Boolean> get() = _hasPermissionIssues

    private val _hasUnsyncedBeforeStudyEnd = MutableStateFlow(false)
    val hasUnsyncedBeforeStudyEnd: StateFlow<Boolean> get() = _hasUnsyncedBeforeStudyEnd

    /** UI trees still wait for on-device content extraction; they upload once it has handled them. */
    private val _contentExtractionPending = MutableStateFlow(false)
    val contentExtractionPending: StateFlow<Boolean> get() = _contentExtractionPending

    val uploadWorkInfo: StateFlow<WorkInfo?> = WorkManager.getInstance(application)
        .getWorkInfosByTagFlow(UploadWorkTag.FINAL_UPLOAD_MANUAL.tag)
        .map { workInfos -> workInfos.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.Lazily, null)

    val duringStudyUploadWorkInfo: StateFlow<WorkInfo?> = WorkManager.getInstance(application)
        .getWorkInfosByTagFlow(UploadWorkTag.STALE_UPLOAD_MANUAL.tag)
        .map { workInfos -> workInfos.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.Lazily, null)

    // Room re-runs this query on every LogData write, including writes from the :remote process.
    // Only keep it subscribed while the home screen is visible, not for the ViewModel's lifetime.
    // distinctUntilChanged: the answer rarely flips, so repeated values shouldn't reach Compose.
    val hasStaleUnsyncedItems: StateFlow<Boolean> = database.logDataDao().hasUnsyncedBeforeFlow(
        System.currentTimeMillis() - StaleUnsyncedSensorReadingsCheckWorker.STALE_DURATION)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    init {
        load()
    }

    fun load() {
        checkEnrolment()
        checkIfStudyIsRunning()
        getStudyDetails()
        checkPermissions()
        checkUnsyncedBeforeEnd()
        refreshPendingQuestionnaires()
    }

    fun refreshPendingQuestionnaires() {
        _pendingQuestionnairesTimestamp.value = System.currentTimeMillis()
    }

    private fun checkPermissions() {
        viewModelScope.launch {
            val permissions = PermissionManager.checkAll(getApplication())
            _hasPermissionIssues.value = permissions.values.any { !it }
        }
    }

    private fun checkUnsyncedBeforeEnd() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val studyEndTimestamp = dataStoreManager.timestampStudyEndFlow.first()
                val hasContentExtraction = dataStoreManager.studyFlow.first()?.contentExtraction != null
                // extraction runs after the study end produce readings with timestamp > studyEndTimestamp
                val hasUnsyncedExtraction = hasContentExtraction &&
                        database.logDataDao().hasUnsyncedForSensors(listOf(SENSOR_CONTENT_EXTRACTION, SENSOR_CONTENT_EXTRACTION_RUN))
                _hasUnsyncedBeforeStudyEnd.value =
                        database.logDataDao().hasUnsyncedBefore(studyEndTimestamp) || hasUnsyncedExtraction
                // held-back trees don't count as unsynced above (their upload flag is missing)
                _contentExtractionPending.value = hasContentExtraction &&
                        database.logDataDao().countWithoutFlag(UITreeSensor.NAME, FLAG_EXTRACTION_HANDLED) > 0
            }
        }
    }

    fun openPermissionFix(context: Context) {
        val intent = Intent(context, RecoverPermissionsActivity::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        context.startActivity(intent)
    }

    fun startOnboarding() {
        val intent = Intent(getApplication(), Onboarding::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        getApplication<Application>().startActivity(intent)
    }

    fun resumeStudy(context: Context) {
        LogServiceHelper.startLogService(context.applicationContext)
        pollLogServiceStatus(false)
    }

    fun pauseStudy(context: Context) {
        LogServiceHelper.stopLogService(context.applicationContext)
        pollLogServiceStatus(true)
    }

    private fun pollLogServiceStatus(serviceStopped: Boolean) {
        viewModelScope.launch {
            // Poll service state with timeout (max 5 seconds)
            var attempts = 0
            val maxAttempts = 20
            while (attempts < maxAttempts) {
                delay(250)
                val serviceRunning = isServiceRunning(LogService::class.java)

                if (serviceRunning xor serviceStopped) {
                    break
                }

                attempts++
            }
            checkIfStudyIsRunning()
        }
    }

    fun openSettings(context: Context) {
        val intent = Intent(getApplication(), StudyInfo::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        context.startActivity(intent)
    }

    fun openPendingQuestionnaire(context: Context, pending: QuestionnaireInboxItem) {
        val trigger = fullQuestionnaireJson.decodeFromString<QuestionnaireTrigger>(pending.pendingQuestionnaire.triggerJson)

        val intent = Intent(context, QuestionnaireActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(QuestionnaireActivity.INTENT_TRIGGER_ID, trigger.id)
            putExtra(QuestionnaireActivity.INTENT_PENDING_QUESTIONNAIRE_ID, pending.pendingQuestionnaire.uid.toString())
        }

        context.startActivity(intent)
    }

    private fun checkEnrolment() {
        viewModelScope.launch {
            val token = dataStoreManager.tokenFlow.first()
            _isEnrolled.value = token.isNotEmpty()
        }
    }

    private fun checkIfStudyIsRunning() {
        viewModelScope.launch {
            val isRunning = isServiceRunning(LogService::class.java)
            _isStudyRunning.value = isRunning
        }
    }

    private fun getStudyDetails() {
        viewModelScope.launch {
            setCurrentStudyDay()
            var study = dataStoreManager.studyFlow.first()
            if (study != null) {
                _study.value = study
            } else {
                // try fetching from backend
                val studyId = dataStoreManager.studyIdFlow.first()
                val api = ApiClient.getInstance(getApplication())
                study = loadStudy(api, studyId)
                if (study != null) {
                    _study.value = study
                    // persist study
                    studyRepository.saveStudy(study)
                }
            }
        }
    }

    private suspend fun setCurrentStudyDay() {
        val unixStarted = dataStoreManager.timestampStudyStartedFlow.first()
        _currentDay.value = calculateCurrentStudyDay(unixStarted)
    }

    fun enqueueUploadJob(workTag: UploadWorkTag = UploadWorkTag.FINAL_UPLOAD_MANUAL) {
        viewModelScope.launch {
            val token = dataStoreManager.tokenFlow.first()
            enqueueSingleSensorReadingsUploadWorker(
                this@StudyHomeViewModel.application,
                token,
                workTag,
                true
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StudyHome(viewModel: StudyHomeViewModel = viewModel()) {
    val isEnrolled = viewModel.isEnrolled.collectAsState()
    val isStudyRunning = viewModel.isStudyRunning.collectAsState()
    val isStudyPaused = viewModel.isStudyPaused.collectAsState()
    val currentDay = viewModel.currentDay.collectAsState()
    val study = viewModel.study.collectAsState()
    val onboardingStep = viewModel.onboardingStepFlow.collectAsState()
    val pendingQuestionnaires = viewModel.pendingQuestionnairesFlow.collectAsState()
    val studyState by viewModel.studyStateFlow.collectAsState()
    val hasPermissionIssues = viewModel.hasPermissionIssues.collectAsState()
    val hasUnsyncedBeforeEnd = viewModel.hasUnsyncedBeforeStudyEnd.collectAsState()
    val contentExtractionPending = viewModel.contentExtractionPending.collectAsState()
    val uploadWorkInfo = viewModel.uploadWorkInfo.collectAsState()
    val duringStudyUploadWorkInfo = viewModel.duringStudyUploadWorkInfo.collectAsState()
    val hasStaleUnsyncedItems = viewModel.hasStaleUnsyncedItems.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var visible by remember { mutableStateOf(false) }
    val density = LocalDensity.current

    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()

    Scaffold(topBar = {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                titleContentColor = MaterialTheme.colorScheme.primary,
            ),
            title = { Text("WHALE") }
        )
    }, modifier = Modifier.fillMaxSize()) { innerPadding ->
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically {
                with(density) { -60.dp.roundToPx() }
            } + fadeIn(initialAlpha = 0.2f),
            exit = slideOutVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier
                    .padding(innerPadding)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    stringResource(R.string.welcome_to_whale),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    fontSize = 36.sp
                )

                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(
                        stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        fontSize = 36.sp
                    )
                    Image(
                        painter = painterResource(id = R.drawable.whale),
                        contentDescription = "",
                        Modifier.width(96.dp)
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Show appropriate screen based on study state
                when (studyState) {
                    StudyState.RUNNING, StudyState.NOT_ENROLLED -> {
                        if (isEnrolled.value && !onboardingStep.value.startedButIncomplete()) {
                            // Filter questionnaires for active study
                            val activeStudyInboxItems = pendingQuestionnaires.value
                                .filter { it.validDistance > kotlin.time.Duration.ZERO }
                                .map { it.toInboxItem() }

                            ActiveStudyScreen(
                                currentDay = currentDay.value,
                                study = study.value,
                                isStudyRunning = isStudyRunning.value,
                                isStudyPaused = isStudyPaused.value,
                                hasPermissionIssues = hasPermissionIssues.value,
                                duringStudyUploadWorkInfo = duringStudyUploadWorkInfo,
                                hasStaleUnsyncedItems = hasStaleUnsyncedItems,
                                questionnaireInboxItems = activeStudyInboxItems,
                                onResumeStudy = { viewModel.resumeStudy(context) },
                                onPauseStudy = { viewModel.pauseStudy(context) },
                                onFixPermissions = { viewModel.openPermissionFix(context) },
                                onOpenQuestionnaire = { viewModel.openPendingQuestionnaire(context, it) },
                                onOpenSettings = { viewModel.openSettings(context) },
                                onEnqueueStaleUpload = { viewModel.enqueueUploadJob(UploadWorkTag.STALE_UPLOAD_MANUAL) }
                            )
                        } else {
                            NotEnrolledScreen(
                                resumingOnboarding = onboardingStep.value.startedButIncomplete(),
                                onStartOnboarding = { viewModel.startOnboarding() }
                            )
                        }
                    }
                    StudyState.CANCELLED -> {
                        StudyCancelledScreen(
                            onOpenSettings = { viewModel.openSettings(context) }
                        )
                    }
                    StudyState.ENDED -> {
                        val endedStudyInboxItems = pendingQuestionnaires.value.map { it.toInboxItem() }

                        StudyEndedScreen(
                            uploadWorkInfo = uploadWorkInfo.value,
                            hasUnsyncedItems = hasUnsyncedBeforeEnd.value,
                            contentExtractionPending = contentExtractionPending.value,
                            questionnaireInboxItems = endedStudyInboxItems,
                            onOpenQuestionnaire = { viewModel.openPendingQuestionnaire(context, it) },
                            onOpenSettings = { viewModel.openSettings(context) },
                            onEnqueueUpload = { viewModel.enqueueUploadJob() }
                        )
                    }
                    StudyState.LOADING -> {
                        LoadingScreen()
                    }
                }
            }
        }

        LaunchedEffect(lifecycleState) {
            when (lifecycleState) {
                androidx.lifecycle.Lifecycle.State.RESUMED -> {
                    viewModel.load()
                    visible = true // required for animation
                }
                else -> {}
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
fun StudyHomePreview() {
    AppandroidTheme {
        StudyHome()
    }
}