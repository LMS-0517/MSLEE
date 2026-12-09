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
    const val LOOK = "look"
    const val TAP_POINT = "tap_point"
    const val MEDIA = "media"
    const val AUTOPLAY = "autoplay"
    const val AUTOSCROLL = "autoscroll"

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
            listOf(
                ParamSpec("element_id", INTEGER, ELEMENT_ID),
                ParamSpec("purpose", STRING, PURPOSE),
                ParamSpec(
                    "method", STRING,
                    "누르는 방식. 보통은 click. 눌렀는데 아무 반응이 없었을 때만 touch(그 자리를 손가락처럼 직접 터치)로 다시 시도합니다.",
                    listOf("click", "touch"),
                ),
            ),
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
            MEDIA,
            "재생 중인 음악·영상 앱에 미디어 키를 보냅니다(이어폰 버튼과 같음). 다음 곡·이전 곡·일시정지·다시 재생은 " +
                "화면에서 버튼을 찾지 말고 이 도구를 먼저 쓰세요. 어느 화면에 있든 동작합니다.",
            listOf(
                ParamSpec(
                    "action", STRING,
                    "play: 재생(이어서 재생). pause: 일시정지. next: 다음 곡. previous: 이전 곡.",
                    listOf("play", "pause", "next", "previous"),
                ),
            ),
        ),
        ToolSpec(
            AUTOPLAY,
            "연속 재생을 맡깁니다. 줄마다 재생 버튼이 있는 목록에서, 한 곡의 소리가 끝나면 앱이 알아서 다음 줄의 " +
                "재생 버튼을 누르고 화면 끝에서는 아래로 넘깁니다. 당신의 답이 끝난 뒤 뒤에서 계속 돌며, 사용자가 " +
                "'그만'이라고 하거나 다른 화면으로 가면 멈춥니다. 사용자가 '끝나면 다음 곡도 자동으로', '순서대로 계속 " +
                "틀어 줘', '연속 재생'처럼 말하면 못 한다고 하지 말고 이 도구를 쓰세요. 이 도구가 첫 곡도 눌러 주므로 " +
                "재생 버튼을 따로 tap하지 않습니다.",
            listOf(
                ParamSpec(
                    "element_id", INTEGER,
                    "처음 틀 곡의 재생 버튼 번호. [소리]가 이미 재생 중이면 지금 나오는 곡의 버튼 번호(그 곡이 끝난 뒤 다음 줄부터 이어 갑니다).",
                ),
                ParamSpec(
                    "seconds_each", INTEGER,
                    "한 곡을 몇 초 듣고 넘길지. 사용자가 시간을 말하지 않았으면 0(소리가 끝날 때까지).",
                ),
            ),
        ),
        ToolSpec(
            AUTOSCROLL,
            "자동 스크롤을 맡깁니다. 정한 간격마다 앱이 알아서 화면을 넘깁니다(글·웹소설·만화 읽기). 당신의 답이 끝난 뒤 " +
                "뒤에서 계속 돌며, 사용자가 '그만', '더 빠르게', '더 느리게'라고 말해 조절합니다. 화면 내용을 읽지 않고 " +
                "손가락 동작만 보내므로 화면이 검게 찍히거나 글이 안 읽히는 화면에서도 됩니다.",
            listOf(
                ParamSpec("direction", STRING, "보려는 내용이 있는 쪽. 세로로 읽는 화면은 down, 옆으로 넘기는 화면의 다음 쪽은 right.", listOf("down", "up", "left", "right")),
                ParamSpec("seconds", INTEGER, "넘기는 간격(초). 사용자가 말하지 않았으면 0(기본값 사용)."),
            ),
        ),
        ToolSpec(
            LOOK,
            "지금 화면을 사진으로 봅니다. 사진 속 빨간 상자의 숫자가 [현재 화면]의 요소 번호입니다. " +
                "이름 없는 버튼·아이콘만 있는 버튼이 무엇인지 모를 때, 재생/정지·좋아요처럼 아이콘 모양만 바뀌는 상태를 " +
                "확인할 때, 눌렀는데 글로 된 화면이 그대로라 결과를 알 수 없을 때 씁니다. 명령 한 건에 몇 번만 쓸 수 있습니다.",
            listOf(ParamSpec("reason", STRING, "무엇을 확인하려는지 짧게.")),
        ),
        ToolSpec(
            TAP_POINT,
            "가장 최근 화면 사진의 한 자리를 손가락처럼 직접 터치합니다. 사진에는 보이는데 빨간 상자(요소 번호)가 " +
                "없어서 tap할 수 없는 것에만 씁니다. 예: 웹 화면 아래쪽 팝업의 닫기 ✕, 그림으로만 그려진 버튼. " +
                "번호가 있는 요소는 tap을 쓰세요. look으로 사진을 본 뒤, 다른 동작을 하기 전에만 쓸 수 있습니다.",
            listOf(
                ParamSpec("x", INTEGER, "가장 최근 사진에서 누를 자리의 가로 픽셀 좌표(왼쪽 끝이 0)."),
                ParamSpec("y", INTEGER, "가장 최근 사진에서 누를 자리의 세로 픽셀 좌표(위쪽 끝이 0)."),
                ParamSpec("purpose", STRING, PURPOSE),
            ),
        ),
        ToolSpec(
            ASK_USER,
            "사용자에게 소리 내어 묻고 답을 듣습니다. 명령만으로는 정할 수 없고 잘못 고르면 곤란한 것" +
                "(같은 이름의 연락처가 여럿일 때 등)에만 쓰세요.",
            listOf(ParamSpec("question", STRING, "사용자에게 읽어 줄 짧은 질문 한 문장.")),
        ),
    )
}
