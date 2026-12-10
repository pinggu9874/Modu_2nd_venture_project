package safety.delivery

import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.RegistrationState

object GlassesGate {
    const val recovery = "안경 재연결 필요 · Meta AI에서 이 앱 연결 해제 → 재등록 1회 → 앱 재시작"
    fun ready() = Wearables.registrationState.value == RegistrationState.REGISTERED && Wearables.isDevMode
}
