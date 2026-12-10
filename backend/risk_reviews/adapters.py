"""Local-only adapter contract. No network, model weights or safety classifier."""
from dataclasses import dataclass
from typing import Protocol


@dataclass(frozen=True)
class InputRef:
    source_id: str
    observation_id: str | None
    reasons: tuple[str, ...]


@dataclass(frozen=True)
class AdapterOutput:
    state: str
    title: str
    explanation: str
    uncertainties: tuple[str, ...]
    evidence_ids: tuple[str, ...]


class Adapter(Protocol):
    version: str
    def evaluate(self, inputs: tuple[InputRef, ...]) -> AdapterOutput: ...


class DisconnectedAdapter:
    version = 'disconnected-v1'

    def evaluate(self, inputs):
        return AdapterOutput('not_connected', '실제 AI 모델 미연결',
            '입력 연결 구조만 준비되어 있습니다. 위험 탐지를 실행하지 않았습니다.',
            ('model_not_connected',), tuple(x.observation_id for x in inputs if x.observation_id))


class FixtureAdapter:
    version = 'fixture-v1'

    def __init__(self, scenario):
        if scenario not in ('candidate', 'failure'):
            raise ValueError('Unsupported fixture scenario.')
        self.scenario = scenario

    def evaluate(self, inputs):
        evidence = tuple(x.observation_id for x in inputs if x.observation_id)
        if not inputs or any(not x.observation_id or x.reasons for x in inputs):
            return AdapterOutput('insufficient', '[시험용] 판단 자료 부족',
                '선택한 출처 중 입력 조건을 충족하지 않은 항목이 있습니다. 시험용 후보를 생성하지 않았습니다.',
                ('input_unavailable',), evidence)
        if self.scenario == 'failure':
            return AdapterOutput('failed', '[시험용] 처리 실패 시나리오',
                '오류 처리 흐름을 시험하기 위해 지정한 가상 실패입니다. 실제 모델 오류가 아닙니다.',
                ('adapter_failed',), evidence)
        return AdapterOutput('candidate', '[시험용] 교사 확인 연결 후보',
            '입력 조건을 충족한 가상 관측을 사용해 명시적으로 요청한 후보 시나리오입니다. 위험 탐지나 안전 판단이 아닙니다.',
            ('limited_context',), evidence)
