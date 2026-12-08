package com.mslee.galaxyvoice.core.agent

import com.mslee.galaxyvoice.core.agent.ParamType.INTEGER
import com.mslee.galaxyvoice.core.agent.ParamType.STRING

/** Claude에게 주는 도구 목록. 내용이 바뀌면 프롬프트 캐시가 새로 만들어지므로 실행 중에는 고정한다. */
object ToolDefs {
    const val OPEN_APP = "open_app"
    const val TAP = "tap"
    const val LONG_PRESS = "long_press"
    const val TYPE_TEXT = "type_text"
    const val SCROLL = "scroll"
    const val PRESS = "press"
    const val WAIT = "wait"
    const val ASK_USER = "ask_user"

    private const val ELEMENT_ID = "가장 최근에 받은 화면에서 대상 요소의 번호."
    private const val PURPOSE =
        "이 동작이 사용자에게 무슨 의미인지 한 문장으로 적습니다. 보내기·결제·삭제·통화 같은 버튼이면 " +
            "이 문장이 그대로 사용자에게 확인 질문으로 읽히므로 누구에게 무엇을 하는지 구체적으로 적으세요. " +
            "예: 김과장에게 '10분 늦습니다' 메시지 전송"

    val ALL: List<ToolSpec> = listOf(
        ToolSpec(
            OPEN_APP,
            "설치된 앱을 엽니다. 다른 앱으로 가야 할 때는 홈 화면에서 아이콘을 찾지 말고 이 도구를 쓰세요. " +
                "결과로 그 앱의 화면이 돌아옵니다.",
            listOf(ParamSpec("app_name", STRING, "앱 이름. [설치된 앱] 목록에 있는 이름을 그대로 쓰는 것이 가장 정확합니다.")),
        ),
        ToolSpec(
            TAP,
            "현재 화면의 요소를 한 번 누릅니다. 결과로 누른 뒤의 화면이 돌아옵니다.",
            listOf(ParamSpec("element_id", INTEGER, ELEMENT_ID), ParamSpec("purpose", STRING, PURPOSE)),
        ),
        ToolSpec(
            LONG_PRESS,
            "현재 화면의 요소를 길게 누릅니다. 항목의 추가 메뉴(복사, 삭제, 고정 등)를 열 때 씁니다.",
            listOf(ParamSpec("element_id", INTEGER, ELEMENT_ID), ParamSpec("purpose", STRING, PURPOSE)),
        ),
        ToolSpec(
            TYPE_TEXT,
            "입력칸의 내용을 주어진 글로 바꿉니다(원래 있던 내용은 지워집니다). 입력만 하고 전송이나 검색은 하지 " +
                "않으므로, 이어서 전송 버튼을 tap하거나 press로 enter를 누르세요.",
            listOf(
                ParamSpec("element_id", INTEGER, "입력칸의 번호. 종류가 '입력칸'인 요소만 가능합니다."),
                ParamSpec("text", STRING, "입력할 글."),
            ),
        ),
        ToolSpec(
            SCROLL,
            "화면이나 목록을 넘겨 지금 보이지 않는 내용을 봅니다.",
            listOf(
                ParamSpec(
                    "direction", STRING,
                    "보고 싶은 내용이 있는 쪽. 아래쪽에 있는 내용을 더 보려면 down, 위쪽은 up.",
                    listOf("up", "down", "left", "right"),
                ),
                ParamSpec("element_id", INTEGER, "넘길 영역의 번호. 화면 전체를 넘기려면 0."),
            ),
        ),
        ToolSpec(
            PRESS,
            "시스템 키를 누릅니다.",
            listOf(
                ParamSpec(
                    "key", STRING,
                    "back: 뒤로 가기. home: 홈 화면. recents: 최근 앱 목록. notifications: 알림창 열기. " +
                        "enter: 방금 입력한 칸에서 키보드의 엔터(검색·이동) 키.",
                    listOf("back", "home", "recents", "notifications", "enter"),
                ),
            ),
        ),
        ToolSpec(
            WAIT,
            "화면이 아직 불러오는 중일 때 잠시 기다렸다가 화면을 다시 읽습니다.",
            listOf(ParamSpec("seconds", INTEGER, "기다릴 시간(초). 1에서 10 사이.")),
        ),
        ToolSpec(
            ASK_USER,
            "사용자에게 소리 내어 묻고 답을 듣습니다. 명령만으로는 정할 수 없고 잘못 고르면 곤란한 것" +
                "(같은 이름의 연락처가 여럿일 때 등)에만 쓰세요.",
            listOf(ParamSpec("question", STRING, "사용자에게 읽어 줄 짧은 질문 한 문장.")),
        ),
    )
}
