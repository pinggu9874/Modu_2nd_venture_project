"""Three read-only, deterministic teacher queries. No LLM or external API."""
import re
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework.response import Response
from rest_framework.exceptions import PermissionDenied
from observations.models import Event
from observations.views import InputView
from observations.device_auth import DeviceAuthentication, IsDevicePrincipal
from gatherings.models import Round, Membership
from operations.models import SafetyCase
from fieldwork.models import StudentSample
from . import services as s

def classify(text):
    compact=re.sub(r'\s+','',text).rstrip('?？.!')
    if compact in ('아직응답하지않은학생누구야','미응답학생누구야','미응답학생'):return 'missing',None
    if compact in ('미확인사건있어','미확인사건','미종결사건'):return 'cases',None
    match=re.fullmatch(r'(.+?)\s+마지막\s*위치[?？.!]?',text.strip())
    if match:return 'location',match[1].strip().strip('"\'“”')
    return 'unsupported',None

def answer(event,raw):
    s.keys(raw,('query',));s.text(raw['query'],200)
    text=raw['query'].strip()
    if not text:s.bad('empty_query')
    kind,target=classify(text);now=timezone.now()
    out=dict(event_id=str(event.pk),generated_at=s.iso(now),kind=kind,status='answer',mutated=False,
             answer='',evidence=[],limitations='조회만 합니다. 인지·직접 확인·호출·종료는 실행하지 않습니다.')
    if kind=='missing':
        r=Round.objects.filter(event=event).order_by('-number').first()
        if not r:out['answer']='집합 호출 기록이 없습니다.';return out
        rows=r.targets.filter(disposition__in=['expected','late']);pending=rows.filter(acknowledged_at=None)
        names=list(pending.order_by('display_name','pk').values_list('display_name',flat=True)[:50]);n=pending.count()
        last=rows.exclude(acknowledged_at=None).order_by('-acknowledged_at').values_list('acknowledged_at',flat=True).first()
        out['answer']=f'{r.number}회차 미응답 {n}명'+(': '+', '.join(names) if names else '입니다.')+(' (처음 50명 표시)' if n>50 else '')
        out['evidence']=[f'호출 시각: {s.iso(r.created_at)}',f'회차 상태: {r.status}',f'최근 학생 응답: {s.iso(last) or "기록 없음"}',
            '결석·귀가·명단 해제는 응답 대상에서 제외합니다. 교사 직접 확인은 학생 응답과 별개입니다.']
    elif kind=='cases':
        rows=SafetyCase.objects.filter(event=event).exclude(state='resolved');n=rows.count()
        unack=rows.filter(teacher_ack_at=None).count()
        out['answer']=f'미종결 사건 {n}건, 그중 교사 미인지 {unack}건입니다.'
        out['evidence']=[f'사건 {c.sequence} · {c.member.display_name} · {c.state} · 접수 {s.iso(c.received_at)} · 인지 {s.iso(c.teacher_ack_at) or "미인지"}'
            for c in rows.select_related('member').order_by('-sequence')[:50]]
        if n>50:out['evidence'].append('최근 50건만 표시합니다. 전체 사건 화면에서 나머지를 확인하세요.')
    elif kind=='location':
        members=list(Membership.objects.filter(event=event,role='student',active=True,user__is_active=True,display_name=target).order_by('pk')[:2])
        if len(members)!=1:
            out['status']='ambiguous';out['answer']='같은 이름의 학생이 여러 명입니다. 명단에서 구분한 뒤 다시 질문하세요.' if members else '이 행사 명단에서 이름이 정확히 일치하는 학생을 찾지 못했습니다. 이름을 확인해 주세요.'
            return out
        row=StudentSample.objects.filter(share__event=event,share__member=members[0],kind='location',disposition='accepted').order_by('-observed_at','-received_at','-id').only('observed_at','received_at','payload').first()
        if not row:out['answer']=target+' 학생의 확인 가능한 위치 기록이 없습니다.';return out
        age=(now-row.observed_at).total_seconds();p=row.payload
        out['answer']=target+' 학생의 마지막 수신 위치입니다. '+('오래되었거나 시각이 불확실한 기록입니다. 현재 위치로 판단하지 마세요.' if age<0 or age>30 else '현재 위치나 안전을 보장하지 않습니다.')
        out['evidence']=[f'측정 시각: {s.iso(row.observed_at)}',f'수신 시각: {s.iso(row.received_at)}',
            f'위도 {p.get("lat","미확인")} · 경도 {p.get("lon","미확인")} · 정확도 {p.get("accuracy_m","미확인")}m']
    else:
        out['status']='unsupported';out['answer']='지원하는 질문: 아직 응답하지 않은 학생 누구야? / 미확인 사건 있어? / 이름 마지막 위치. 다른 동작은 실행하지 않았습니다.'
    return out

class TeacherQuery79(InputView):
    def post(self,request,event_id):
        event=get_object_or_404(Event,pk=event_id);s.teacher(event,request.user)
        return Response(answer(event,request.data))

class DeviceQuery79(InputView):
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]
    def post(self,request,event_id,source_id):
        b,_=s.device_binding(request.user,event_id,source_id)
        if b.source.modality!='location' or b.session.ended_at or s.closed(b.session.event):raise PermissionDenied()
        return Response({**answer(b.session.event,request.data),'session_id':str(b.session_id)})
