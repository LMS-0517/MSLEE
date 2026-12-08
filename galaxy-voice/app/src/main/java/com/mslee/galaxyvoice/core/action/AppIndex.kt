package com.mslee.galaxyvoice.core.action

import com.mslee.galaxyvoice.core.voice.Hangul

data class AppEntry(val label: String, val packageName: String)

sealed interface AppMatch {
    data class Found(val app: AppEntry) : AppMatch
    data class Ambiguous(val candidates: List<AppEntry>) : AppMatch
    data object NotFound : AppMatch
}

/** 말로 부른 앱 이름을 설치된 앱과 맞춘다. "카톡" 같은 줄임말과 영어 이름 앱의 한국어 발음을 안다. */
class AppIndex(apps: List<AppEntry>) {
    val apps: List<AppEntry> = apps.distinctBy { it.packageName }.sortedBy { it.label }
    private val byPackage: Map<String, AppEntry> = this.apps.associateBy { it.packageName }

    fun labels(limit: Int = 200): List<String> = apps.map { it.label }.distinct().take(limit)

    /**
     * @param strict 켜면 이름이 정확히 같거나 알려진 별칭일 때만 찾는다(AI 없이 바로 여는 경로용).
     */
    fun find(query: String, strict: Boolean = false): AppMatch {
        byPackage[query.trim()]?.let { return AppMatch.Found(it) }
        val q = normalize(stripAppWord(query))
        if (q.isEmpty()) return AppMatch.NotFound

        apps.firstOrNull { normalize(it.label) == q }?.let { return AppMatch.Found(it) }
        ALIASES[q]?.firstNotNullOfOrNull { byPackage[it] }?.let { return AppMatch.Found(it) }
        // 잘못 들린 이름("가톡" → 카톡)은 소리가 가장 가까운 앱 하나가 분명할 때만 고른다.
        Hangul.closest(q, apps) { app -> listOf(app.label) + aliasesOf(app.packageName) }?.let { return AppMatch.Found(it) }
        if (strict || q.length < 2) return AppMatch.NotFound

        val partial = apps.filter { normalize(it.label).contains(q) }
        if (partial.isEmpty()) return AppMatch.NotFound
        if (partial.size == 1) return AppMatch.Found(partial[0])
        val prefixed = partial.filter { normalize(it.label).startsWith(q) }
        if (prefixed.size == 1) return AppMatch.Found(prefixed[0])
        return AppMatch.Ambiguous(partial.take(6))
    }

    private fun aliasesOf(packageName: String): List<String> = ALIAS_NAMES[packageName].orEmpty()

    companion object {
        private val NOISE = Regex("[\\s\\p{Punct}·]+")
        private val APP_WORD = Regex("\\s*(앱|어플|어플리케이션|애플리케이션)$")

        fun normalize(s: String): String = s.lowercase().replace(NOISE, "")
        private fun stripAppWord(s: String): String = s.trim().replace(APP_WORD, "")

        /** 부르는 말(공백 없이, 소문자) → 후보 패키지(앞에서부터 설치된 것을 고른다). */
        private val ALIASES: Map<String, List<String>> = buildMap {
            fun alias(pkgs: List<String>, vararg names: String) = names.forEach { put(normalize(it), pkgs) }
            alias(listOf("com.kakao.talk"), "카톡", "카카오톡", "kakaotalk")
            alias(listOf("com.google.android.youtube"), "유튜브", "유투브", "유튭", "youtube")
            alias(listOf("com.google.android.apps.youtube.music"), "유튜브 뮤직", "유튜브뮤직", "유튭뮤직", "youtube music")
            alias(listOf("com.android.chrome"), "크롬", "chrome", "구글 크롬")
            alias(listOf("com.sec.android.app.sbrowser"), "인터넷", "삼성 인터넷", "삼성인터넷")
            alias(listOf("com.google.android.gm"), "지메일", "g메일", "gmail", "쥐메일")
            alias(listOf("com.google.android.apps.maps"), "구글 지도", "구글맵", "구글 맵", "구글지도", "google maps")
            alias(listOf("com.nhn.android.nmap"), "네이버 지도", "네이버지도", "네이버맵")
            alias(listOf("net.daum.android.map"), "카카오맵", "카카오 맵", "카카오지도")
            alias(listOf("com.skt.tmap.ku"), "티맵", "tmap", "티 맵")
            alias(listOf("com.kakao.taxi"), "카카오t", "카카오 티", "카카오택시", "카카오 택시")
            alias(listOf("com.nhn.android.search"), "네이버", "naver")
            alias(listOf("com.google.android.googlequicksearchbox"), "구글", "google")
            alias(listOf("com.android.vending"), "플레이스토어", "플레이 스토어", "구글 플레이", "play 스토어", "play store", "스토어")
            alias(listOf("com.sec.android.app.samsungapps"), "갤럭시 스토어", "갤럭시스토어", "galaxy store")
            alias(listOf("com.samsung.android.app.watchmanager"), "갤럭시 웨어러블", "웨어러블", "galaxy wearable")
            alias(listOf("com.instagram.android"), "인스타", "인스타그램", "instagram")
            alias(listOf("com.facebook.katana"), "페북", "페이스북", "facebook")
            alias(listOf("com.twitter.android"), "트위터", "엑스", "twitter", "x")
            alias(listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"), "틱톡", "tiktok")
            alias(listOf("org.telegram.messenger"), "텔레그램", "telegram")
            alias(listOf("com.whatsapp"), "왓츠앱", "whatsapp")
            alias(listOf("com.discord"), "디스코드", "디코", "discord")
            alias(listOf("com.Slack"), "슬랙", "slack")
            alias(listOf("us.zoom.videomeetings"), "줌", "zoom")
            alias(listOf("com.netflix.mediaclient"), "넷플릭스", "넷플", "netflix")
            alias(listOf("com.spotify.music"), "스포티파이", "spotify")
            alias(listOf("com.iloen.melon"), "멜론", "melon")
            alias(listOf("com.coupang.mobile"), "쿠팡", "coupang")
            alias(listOf("com.sampleapp"), "배민", "배달의민족", "배달의 민족")
            alias(listOf("com.towneers.www"), "당근", "당근마켓", "당근 마켓")
            alias(listOf("com.openai.chatgpt"), "챗지피티", "챗gpt", "chatgpt", "지피티")
            alias(listOf("com.anthropic.claude"), "클로드", "claude")
            alias(listOf("com.android.settings"), "설정", "환경설정", "세팅", "settings")
            alias(listOf("com.samsung.android.dialer", "com.google.android.dialer"), "전화", "전화기", "phone")
            alias(listOf("com.samsung.android.messaging", "com.google.android.apps.messaging"), "메시지", "문자", "문자메시지", "messages")
            alias(listOf("com.samsung.android.app.contacts", "com.google.android.contacts"), "연락처", "주소록", "contacts")
            alias(listOf("com.sec.android.app.camera", "com.google.android.GoogleCamera"), "카메라", "camera", "사진기")
            alias(listOf("com.sec.android.gallery3d", "com.google.android.apps.photos"), "갤러리", "사진첩", "gallery", "사진")
            alias(listOf("com.sec.android.app.clockpackage", "com.google.android.deskclock"), "시계", "알람", "clock")
            alias(listOf("com.samsung.android.calendar", "com.google.android.calendar"), "캘린더", "달력", "일정", "calendar")
            alias(listOf("com.sec.android.app.popupcalculator", "com.google.android.calculator"), "계산기", "calculator")
            alias(listOf("com.sec.android.app.myfiles", "com.google.android.apps.nbu.files"), "내 파일", "내파일", "파일", "files")
            alias(listOf("com.samsung.android.app.notes"), "삼성 노트", "삼성노트", "노트", "메모")
            alias(listOf("com.sec.android.app.voicenote"), "음성 녹음", "음성녹음", "녹음기", "녹음")
        }

        /** 패키지 → 부르는 말들(소리로 가깝게 맞출 때 쓴다). */
        private val ALIAS_NAMES: Map<String, List<String>> = buildMap<String, MutableList<String>> {
            ALIASES.forEach { (name, pkgs) -> pkgs.forEach { getOrPut(it) { ArrayList() } += name } }
        }
    }
}
