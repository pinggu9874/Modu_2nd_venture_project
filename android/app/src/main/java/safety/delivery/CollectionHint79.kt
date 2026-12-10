package safety.delivery

internal object CollectionHint79 {
    data class Hint(val code:String,val message:String,val action:String)
    fun resolve(closed:Boolean,active:Boolean,http:Int,timedOut:Boolean,contact:Boolean,fieldAllowed:Boolean):Hint = when {
        closed->Hint("closed","행사 종료됨 · 기존 기록은 보존됩니다.","다른 행사 설정 확인")
        !active->Hint("inactive","수집 세션 중지됨 · 기존 기록은 보존됩니다.","기기 설정 확인")
        http in setOf(401,403)->Hint("authorization","권한 만료 또는 접근 거절 · 자격을 확인하세요.","권한 확인 후 재조회")
        timedOut->Hint("timeout","상태 확인 시간 초과 · 새 수집을 중단했습니다.","상태 다시 확인")
        !contact->Hint("connection","서버 연결 실패 또는 응답 미확인 · 새 수집을 중단했습니다.","연결 다시 확인")
        !fieldAllowed->Hint("field","교사 세션 수집 승인 대기 · 현장 설정을 확인하세요.","현장 설정 확인")
        else->Hint("ready","서버 상태 확인됨", "상태 다시 확인")
    }
}
