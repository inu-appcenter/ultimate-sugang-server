package uss.code.registration.service

import com.zaxxer.hikari.HikariDataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import uss.code.course.domain.Course
import uss.code.course.domain.CourseArea
import uss.code.course.domain.CourseClassification
import uss.code.course.domain.CourseCollege
import uss.code.course.domain.CourseDepartment
import uss.code.course.domain.CourseGrade
import uss.code.course.domain.CourseType
import uss.code.course.fixture.CourseFixture
import uss.code.course.repository.CourseRepository
import uss.code.global.exception.domain.RestApiException
import uss.code.global.infra.MySqlIntegrationTest
import uss.code.member.fixture.MemberFixture
import uss.code.member.repository.MemberRepository
import uss.code.registration.repository.RegistrationRepository
import java.io.File
import java.sql.SQLException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MINUTES
import javax.sql.DataSource
import kotlin.math.ceil

@MySqlIntegrationTest
@Tag("experiment")
@TestPropertySource(
    properties = [
        "spring.datasource.hikari.maximum-pool-size=110",
        "spring.datasource.hikari.minimum-idle=110",
    ],
)
class RegistrationServiceLockStrategyTest(
    private val registrationService: RegistrationService,

    private val registrationRepository: RegistrationRepository,
    private val memberRepository: MemberRepository,
    private val courseRepository: CourseRepository,

    private val jdbcTemplate: JdbcTemplate,
    private val dataSource: DataSource,
) {
    private var memberIds: List<Long> = emptyList()

    @BeforeEach
    fun setUp() {
        val members = (1..REQUESTS).map { MemberFixture.createMember() }
        memberIds = memberRepository.saveAll(members).map { it.id }
    }

    @AfterEach
    fun tearDown() {
        registrationRepository.deleteAllInBatch()
        courseRepository.deleteAllInBatch()
        memberRepository.deleteAllInBatch()
    }

    @Test
    fun 같은_강의에_동시에_신청해도_카운터와_신청_수가_일치한다() {
        //given
        val poolSize = dataSource.unwrap(HikariDataSource::class.java).maximumPoolSize
        runRound(WARMUP_LABEL, memberIds.take(WARMUP_REQUESTS), WARMUP_THREADS)

        //when
        val rounds = (1..ROUNDS).map { round -> runRound("r$round", memberIds, THREADS) }

        //then
        report(rounds, poolSize)
        assertThat(rounds).hasSize(ROUNDS).allSatisfy { round ->
            assertThat(round.counter).isEqualTo(round.registrationRows)
            assertThat(round.counter).isLessThanOrEqualTo(round.capacity)
            assertThat(round.outcomes[SUCCESS] ?: 0).isEqualTo(round.registrationRows)
        }
    }

    private fun runRound(
        label: String,
        members: List<Long>,
        threads: Int,
    ): RoundResult {
        registrationRepository.deleteAllInBatch()
        val course = courseRepository.save(courseFor(label, members.size))
        val lockBefore = lockStatus()

        val startedAt = System.nanoTime()
        val attempts = runConcurrently(course.id, members, threads)
        val elapsedMs = (System.nanoTime() - startedAt) / NANOS_PER_MILLI

        val lockAfter = lockStatus()
        val counter = checkNotNull(
            jdbcTemplate.queryForObject("SELECT current_enrollment FROM courses WHERE id = ?", Int::class.java, course.id),
        )
        val registrationRows = checkNotNull(
            jdbcTemplate.queryForObject("SELECT COUNT(*) FROM registrations WHERE course_id = ?", Int::class.java, course.id),
        )

        return RoundResult(
            label = label,
            requests = members.size,
            threads = threads,
            capacity = members.size,
            elapsedMs = elapsedMs,
            attempts = attempts,
            outcomes = attempts.groupingBy { it.outcome }.eachCount(),
            counter = counter,
            registrationRows = registrationRows,
            lockWaits = lockAfter.delta(lockBefore, ROW_LOCK_WAITS),
            lockTimeMs = lockAfter.delta(lockBefore, ROW_LOCK_TIME),
        )
    }

    private fun runConcurrently(
        courseId: Long,
        members: List<Long>,
        threads: Int,
    ): List<Attempt> {
        val executor = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(minOf(threads, members.size))
        val start = CountDownLatch(1)

        val futures = members.map { memberId ->
            executor.submit(
                Callable {
                    ready.countDown()
                    start.await()
                    register(memberId, courseId)
                },
            )
        }

        ready.await()
        start.countDown()
        val attempts = futures.map { it.get(ROUND_TIMEOUT_MINUTES, MINUTES) }
        executor.shutdown()

        return attempts
    }

    private fun register(
        memberId: Long,
        courseId: Long,
    ): Attempt {
        val begin = System.nanoTime()
        var conflicts = 0
        var deadlocks = 0
        var lockTimeouts = 0

        while (conflicts + deadlocks + lockTimeouts < MAX_RETRIES) {
            val outcome = try {
                registrationService.registerCourse(memberId, courseId)
                SUCCESS
            } catch (e: RestApiException) {
                e.exceptionCode.name
            } catch (e: Exception) {
                classify(e)
            }

            when (outcome) {
                CONFLICT -> conflicts++
                DEADLOCK -> deadlocks++
                LOCK_TIMEOUT -> lockTimeouts++
                else -> return Attempt(
                    outcome = outcome,
                    conflicts = conflicts,
                    deadlocks = deadlocks,
                    lockTimeouts = lockTimeouts,
                    latencyMs = (System.nanoTime() - begin) / NANOS_PER_MILLI,
                )
            }
        }

        return Attempt(
            outcome = GAVE_UP,
            conflicts = conflicts,
            deadlocks = deadlocks,
            lockTimeouts = lockTimeouts,
            latencyMs = (System.nanoTime() - begin) / NANOS_PER_MILLI,
        )
    }

    private fun classify(e: Throwable): String {
        val chain = generateSequence(e) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
        val names = chain.map { it.javaClass.name }

        if (names.any { it.contains("OptimisticLock") || it.contains("StaleObjectState") || it.contains("StaleState") }) {
            return CONFLICT
        }

        val sqlErrorCode = chain.filterIsInstance<SQLException>().firstOrNull { it.errorCode != 0 }?.errorCode
        return when (sqlErrorCode) {
            MYSQL_DEADLOCK -> DEADLOCK
            MYSQL_LOCK_WAIT_TIMEOUT -> LOCK_TIMEOUT
            else -> "ERROR:${chain.last().javaClass.simpleName}"
        }
    }

    private fun courseFor(
        label: String,
        capacity: Int,
    ): Course {
        return CourseFixture.createCourse(
            "락실험강의$label",
            "Lock Experiment $label",
            "EXP0004",
            "EXP0004$label",
            CourseCollege.INFORMATION_TECHNOLOGY,
            CourseDepartment.COMPUTER_ENGINEERING,
            CourseClassification.MAJOR_CORE,
            CourseArea.MAJOR_CORE,
            CourseType.LECTURE,
            CourseGrade.SOPHOMORE,
            3,
            false,
            capacity,
            0,
        )
    }

    private fun lockStatus(): LockStatus {
        val values = runCatching {
            jdbcTemplate.queryForList("SHOW GLOBAL STATUS WHERE Variable_name IN ('$ROW_LOCK_WAITS', '$ROW_LOCK_TIME')")
                .associate { it["Variable_name"].toString() to it["Value"].toString().toLong() }
        }.getOrDefault(emptyMap())

        return LockStatus(values)
    }

    private fun report(
        rounds: List<RoundResult>,
        poolSize: Int,
    ) {
        val strategy = System.getProperty(STRATEGY_PROPERTY, UNKNOWN_STRATEGY)
        val lines = rounds.map { it.summaryLine(strategy) }
        println("[E0-4] strategy=$strategy requests=$REQUESTS threads=$THREADS pool=$poolSize rounds=$ROUNDS")
        lines.forEach { println(it) }

        val json = rounds.joinToString(prefix = "[\n", postfix = "\n]", separator = ",\n") { it.json(strategy, poolSize) }
        File(RESULT_DIR).mkdirs()
        File("$RESULT_DIR/e0-4-$strategy.json").writeText(json)
    }

    private data class Attempt(
        val outcome: String,
        val conflicts: Int,
        val deadlocks: Int,
        val lockTimeouts: Int,
        val latencyMs: Long,
    ) {
        val tries: Int
            get() {
                return 1 + conflicts + deadlocks + lockTimeouts
            }
    }

    private data class LockStatus(
        val values: Map<String, Long>,
    ) {
        fun delta(
            before: LockStatus,
            name: String,
        ): Long? {
            val after = values[name] ?: return null
            val start = before.values[name] ?: return null
            return after - start
        }
    }

    private data class RoundResult(
        val label: String,
        val requests: Int,
        val threads: Int,
        val capacity: Int,
        val elapsedMs: Long,
        val attempts: List<Attempt>,
        val outcomes: Map<String, Int>,
        val counter: Int,
        val registrationRows: Int,
        val lockWaits: Long?,
        val lockTimeMs: Long?,
    ) {
        private val sortedLatency = attempts.map { it.latencyMs }.sorted()
        private val conflicts = attempts.sumOf { it.conflicts }
        private val deadlocks = attempts.sumOf { it.deadlocks }
        private val lockTimeouts = attempts.sumOf { it.lockTimeouts }
        private val maxTries = attempts.maxOfOrNull { it.tries } ?: 0

        private val failWithin3Tries = attempts.count { it.tries > TRIES_LIMIT_FOR_REPORT || it.outcome == GAVE_UP }

        private fun percentile(q: Double): Long {
            if (sortedLatency.isEmpty()) {
                return 0
            }
            val index = (ceil(q * sortedLatency.size).toInt() - 1).coerceIn(0, sortedLatency.size - 1)
            return sortedLatency[index]
        }

        fun summaryLine(strategy: String): String {
            return "[E0-4] $strategy $label: 요청 $requests / 스레드 $threads / 걸린 시간 ${elapsedMs}ms" +
                " / 결과 $outcomes / p50 ${percentile(P50)}ms p99 ${percentile(P99)}ms max ${sortedLatency.lastOrNull()}ms" +
                " / 충돌 재시도 $conflicts / 데드락 $deadlocks / 락 타임아웃 $lockTimeouts / 최다 시도 ${maxTries}번" +
                " / 3번 안에 못 끝났을 요청 $failWithin3Tries" +
                " / 락 대기 ${lockWaits ?: "-"}회 ${lockTimeMs ?: "-"}ms / 카운터 $counter = 신청 행 $registrationRows"
        }

        fun json(
            strategy: String,
            poolSize: Int,
        ): String {
            val outcomeJson = outcomes.entries.joinToString(prefix = "{", postfix = "}") { "\"${it.key}\": ${it.value}" }
            return """  {"strategy": "$strategy", "round": "$label", "requests": $requests, "threads": $threads, "pool": $poolSize,""" +
                """ "elapsed_ms": $elapsedMs, "outcomes": $outcomeJson,""" +
                """ "p50_ms": ${percentile(P50)}, "p99_ms": ${percentile(P99)}, "max_ms": ${sortedLatency.lastOrNull()},""" +
                """ "conflict_retries": $conflicts, "deadlocks": $deadlocks, "lock_timeouts": $lockTimeouts,""" +
                """ "max_tries": $maxTries, "fail_within_3_tries": $failWithin3Tries,""" +
                """ "lock_waits": ${lockWaits ?: "null"}, "lock_time_ms": ${lockTimeMs ?: "null"},""" +
                """ "counter": $counter, "registration_rows": $registrationRows}"""
        }
    }

    companion object {
        private val REQUESTS = System.getProperty("experiment.requests", "500").toInt()
        private val THREADS = System.getProperty("experiment.threads", "100").toInt()
        private val ROUNDS = System.getProperty("experiment.rounds", "3").toInt()

        private const val WARMUP_LABEL = "warmup"
        private const val WARMUP_REQUESTS = 100
        private const val WARMUP_THREADS = 20

        private const val STRATEGY_PROPERTY = "experiment.strategy"
        private const val UNKNOWN_STRATEGY = "unknown"
        private const val RESULT_DIR = "build/experiment"

        private const val SUCCESS = "SUCCESS"
        private const val CONFLICT = "CONFLICT"
        private const val DEADLOCK = "DEADLOCK"
        private const val LOCK_TIMEOUT = "LOCK_TIMEOUT"
        private const val GAVE_UP = "GAVE_UP"

        private const val MAX_RETRIES = 1000
        private const val TRIES_LIMIT_FOR_REPORT = 3
        private const val ROUND_TIMEOUT_MINUTES = 15L
        private const val MAX_CAUSE_DEPTH = 10
        private const val NANOS_PER_MILLI = 1_000_000L

        private const val MYSQL_DEADLOCK = 1213
        private const val MYSQL_LOCK_WAIT_TIMEOUT = 1205

        private const val ROW_LOCK_WAITS = "Innodb_row_lock_waits"
        private const val ROW_LOCK_TIME = "Innodb_row_lock_time"

        private const val P50 = 0.50
        private const val P99 = 0.99
    }
}
