package com.mslee.galaxyvoice.core.safety

/**
 * 화면을 읽지도 조작하지도 않는 앱을 가려낸다.
 * 금융·결제·인증 앱, 비밀번호 관리 앱, 그리고 권한 허용·앱 설치 같은 시스템 화면이 해당된다.
 *
 * @param extraBlocked 사용자가 추가한 패키지 이름 또는 앱 이름(일부만 적어도 됨)
 * @param allowed 사용자가 차단에서 뺀 패키지 이름 또는 앱 이름. 시스템 화면과 이 앱 자신은 뺄 수 없다.
 */
class BlockedApps(
    extraBlocked: Collection<String> = emptyList(),
    allowed: Collection<String> = emptyList(),
    private val ownPackage: String = "com.mslee.galaxyvoice",
) {
    private val extra = extraBlocked.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    private val allow = allowed.map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    fun isBlocked(packageName: String, appLabel: String?): Boolean = reason(packageName, appLabel) != null

    /** 차단 사유. 차단이 아니면 null. */
    fun reason(packageName: String, appLabel: String?): String? {
        val pkg = packageName.trim().lowercase()
        val label = appLabel?.trim().orEmpty()
        if (pkg == ownPackage) return "갤럭시 앱 자신의 설정 화면"
        if (pkg in SYSTEM_SENSITIVE) return "권한 허용·앱 설치 화면"
        if (matches(allow, pkg, label)) return null
        if (matches(extra, pkg, label)) return "사용자가 차단한 앱"
        if (pkg in KNOWN_PACKAGES) return "금융·인증 앱"
        if (packageLooksFinancial(pkg)) return "금융·인증 앱(이름으로 판단)"
        if (labelLooksFinancial(label)) return "금융·인증 앱(이름으로 판단)"
        return null
    }

    private fun matches(list: List<String>, pkg: String, label: String): Boolean {
        if (list.isEmpty()) return false
        val l = label.lowercase()
        return list.any { it == pkg || (l.isNotEmpty() && l.contains(it)) }
    }

    companion object {
        /** 사용자가 풀 수 없는 시스템 화면. 비서가 스스로 권한을 허용하거나 앱을 설치하지 못하게 한다. */
        val SYSTEM_SENSITIVE: Set<String> = setOf(
            "com.google.android.packageinstaller",
            "com.android.packageinstaller",
            "com.samsung.android.packageinstaller",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.samsung.android.permissioncontroller",
        )

        /** 국내에서 많이 쓰는 금융·결제·인증 앱. 여기 없는 앱은 아래의 이름 규칙으로 걸러낸다. */
        val KNOWN_PACKAGES: Set<String> = setOf(
            // 은행
            "com.kbstar.kbbank", "com.kbstar.liivbank", "com.shinhan.sbanking", "com.wooribank.smart.npib",
            "com.kebhana.hanapush", "nh.smart.banking", "nh.smart.allonebank", "com.nh.cashcardapp",
            "com.ibk.android.ionebank", "com.kakaobank.channel", "viva.republica.toss", "com.kbankwith.smartbank",
            "com.smg.spbs", "com.epost.psf.sdsi", "com.scbank.ma30", "kr.co.citibank.citimobile",
            "kr.co.busanbank.mbp", "kr.co.dgb.dgbm", "com.knb.psb", "kr.co.kfcc.mobilebank",
            "com.suhyup.pesmb", "com.cu.sb", "com.kjbank.asb.pbanking", "com.jbbank.smartbank",
            // 간편결제·지갑
            "com.kakaopay.app", "com.samsung.android.spay", "com.samsung.android.spayfw", "com.naverfin.payapp",
            "com.nhnent.payapp", "com.google.android.apps.walletnfcrel", "com.ssg.serviceapp.android.egiftcertificate",
            "com.lottemembers.android", "com.paypal.android.p2pmobile",
            // 카드
            "com.shcard.smartpay", "kr.co.samsungcard.mpocket", "com.hyundaicard.appcard", "com.kbcard.cxh.appcard",
            "com.lcacapp", "com.wooricard.smartapp", "com.hanaskcard.paycla", "kvp.jjy.mispandroid320",
            "nh.smart.nhallonepay", "kr.co.citibank.citicard",
            // 증권·코인
            "com.kiwoom.smartopen", "com.kiwoom.heromts", "com.miraeasset.trade", "com.samsungpop.android.mpop",
            "com.truefriend.neosmartarenewal", "com.wooriwm.txsmart", "com.kbsec.mts.iplustarngm2",
            "com.shinhaninvest.nsmts", "com.dunamu.exchange", "com.btckorea.bithumb", "kr.co.coinone.officialapp",
            "com.linkzen.app", "com.dunamu.stockplus",
            // 인증·비밀번호
            "com.sktelecom.tauth", "com.kt.ktauth", "com.lguplus.smartotp", "kr.go.mobileid",
            "com.samsung.android.samsungpass", "com.samsung.android.samsungpassautofill", "com.samsung.android.authfw",
            "com.google.android.apps.authenticator2", "com.azure.authenticator", "com.authy.authy",
            "com.lastpass.lpandroid", "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.onepassword.android",
            "kr.or.yessign.android", "com.yessign.fido.authenticator", "kr.or.kftc.fsc.dist",
        )

        private val PKG_CONTAINS = listOf(
            "bank", "securities", "stock", "invest", "wallet", "finance", "fintech",
            "authenticator", "insurance", "coin", "crypto", "exchange", "trading",
        )
        private val PKG_SEGMENT_AFFIX = listOf("pay", "card", "auth", "otp")
        private val PKG_AFFIX_EXCEPTIONS = listOf("sdcard", "cardboard", "author")

        fun packageLooksFinancial(pkg: String): Boolean {
            val segments = pkg.lowercase().split('.', '_')
            for (seg in segments) {
                if (PKG_CONTAINS.any { seg.contains(it) }) return true
                if (PKG_AFFIX_EXCEPTIONS.any { seg.startsWith(it) }) continue
                if (PKG_SEGMENT_AFFIX.any { seg.startsWith(it) || seg.endsWith(it) }) return true
            }
            return false
        }

        // "페이"는 "페이지"·"페이스북", "토스"는 "토스트"처럼 금융과 무관한 말에도 들어 있어 뒤 글자를 본다.
        private val LABEL_KO = Regex(
            "은행|뱅크|뱅킹|증권|투자|주식|카드|페이(?![지스])|인증|보험|코인|거래소|지갑|월렛|대출|저축|금고|캐피탈|토스(?!트)|업비트|빗썸|송금",
        )
        private val LABEL_EN = Regex(
            "\\b(bank|banking|pay|wallet|card|otp|authenticator|securities|invest|trading|crypto|coin)\\b|^PASS\\b",
            RegexOption.IGNORE_CASE,
        )

        fun labelLooksFinancial(label: String): Boolean =
            label.isNotBlank() && (LABEL_KO.containsMatchIn(label) || LABEL_EN.containsMatchIn(label))
    }
}
