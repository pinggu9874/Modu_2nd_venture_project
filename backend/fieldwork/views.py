from django.db import IntegrityError, transaction
from django.shortcuts import get_object_or_404
from rest_framework.exceptions import PermissionDenied
from rest_framework.response import Response
from observations.views import InputView
from observations.models import Event
from fieldops import services as field, blobs
from fieldops.views import WireParser, wire_payload
from . import services, sharing, reporting
from .models import WorkItem, WorkReceipt, StudentShare, StudentSample


class WorkView(InputView):
    parser_classes = [WireParser]

    def handle_exception(self, exc):
        if isinstance(exc, IntegrityError) and any(name in str(exc) for name in (
            'work_actor_request', 'share_sample_request', 'share_sample_sequence', 'share_request_member')):
            return Response({'code': 'request_reused'}, status=409)
        return super().handle_exception(exc)

    def actor(self, request):
        if request.headers.get('X-Workflow-Actor') != str(request.user.pk):
            raise PermissionDenied('Actor header required.')

    def event(self, request, event_id, teacher=True):
        event = get_object_or_404(Event, pk=event_id)
        if teacher:
            field.teacher(event, request.user)
        else:
            field.role_for(event, request.user)
        return event


class Commands(WorkView):
    def post(self, request, event_id):
        self.actor(request)
        body, wire = wire_payload(request)
        result = services.command(event_id, request.user, body)
        return Response({**result, 'wire_sha256': wire})


class ShareCommands(WorkView):
    def post(self, request, event_id):
        self.actor(request)
        body, wire = wire_payload(request)
        result = sharing.command(event_id, request.user, body)
        return Response({**result, 'wire_sha256': wire})


class Recovery(WorkView):
    def post(self, request, event_id):
        self.actor(request)
        event = self.event(request, event_id, teacher=False)
        body, wire = wire_payload(request)
        field.keys(body, ('request_id', 'action', 'data'))
        if body['action'] not in ('start_share', 'stop_share'):
            field.teacher(event, request.user)
        rid = field.uid(body['request_id'])
        digest = field.digest(body)
        old = WorkReceipt.objects.filter(event=event, actor=request.user, request_id=rid).first()
        if old and old.digest != digest:
            raise field.Conflict('request_reused')
        if old and old.share_id and field.role_for(event, request.user) == 'student' and old.share.member.user_id != request.user.pk:
            raise PermissionDenied()
        result = old.result if old else {
            'state': 'not_recorded', 'event_id': str(event.pk), 'actor_id': request.user.pk,
            'request_id': rid, 'command_digest': digest}
        return Response({**result, 'wire_sha256': wire})


class Snapshot(WorkView):
    def get(self, request, event_id):
        event = self.event(request, event_id)
        query = WorkItem.objects.filter(event=event)
        before = request.query_params.get('before')
        if before:
            from django.db.models import Q
            moment=field.instant(request.query_params.get('before_time'))
            query=query.filter(Q(updated_at__lt=moment)|Q(updated_at=moment,pk__lt=field.uid(before)))
        rows = list(query.order_by('-updated_at','-pk')[:101])
        return Response({'items': [services.item_json(x) for x in rows[:100]],
            'next': {'before':str(rows[99].pk),'before_time':field.iso(rows[99].updated_at)} if len(rows) > 100 else None,
            'student_locations': sharing.latest_locations(event),
            'statistics': reporting.statistics(event), 'ai_state': 'not_connected'})


class Shares(WorkView):
    def get(self, request, event_id):
        event = self.event(request, event_id, teacher=False)
        query = StudentShare.objects.filter(event=event).select_related('member__user', 'request')
        if field.role_for(event, request.user) == 'student':
            query = query.filter(member=sharing.student(event, request.user))
        before=request.query_params.get('before')
        if before:
            from django.db.models import Q
            moment=field.instant(request.query_params.get('before_time'))
            query=query.filter(Q(created_at__lt=moment)|Q(created_at=moment,pk__lt=field.uid(before)))
        rows = list(query.order_by('-created_at','-pk')[:101])
        return Response({'shares': [sharing.feed(x) for x in rows[:100]], 'has_more': len(rows) > 100,
                         'next':{'before':str(rows[99].pk),'before_time':field.iso(rows[99].created_at)} if len(rows)>100 else None})


class ShareFeed(WorkView):
    def get(self, request, event_id, share_id):
        event = self.event(request, event_id, teacher=False)
        member = sharing.student(event, request.user)
        share = get_object_or_404(StudentShare.objects.select_related('member__user', 'request'),
                                  event=event, member=member, pk=share_id)
        return Response(sharing.student_clock.issue(share, request.user, request.query_params, sharing.feed(share)))


class Samples(WorkView):
    def post(self, request, event_id, share_id):
        self.actor(request)
        body, wire = wire_payload(request)
        return Response(sharing.ingest(event_id, share_id, request.user, body, wire))


class SampleRead(WorkView):
    @transaction.atomic
    def post(self, request, event_id, sample_id):
        self.actor(request)
        event = get_object_or_404(Event.objects.select_for_update(), pk=event_id)
        field.teacher(event, request.user)
        field.keys(request.data, ('request_id',))
        rid = field.uid(request.data['request_id'])
        sample = get_object_or_404(StudentSample, share__event=event, pk=sample_id)
        cmd = {'action': 'read_student_sample', 'sample_id': str(sample_id)}
        digest = field.digest(cmd)
        previous = WorkReceipt.objects.filter(actor=request.user, request_id=rid).first()
        if previous and (previous.event_id != event.pk or previous.digest != digest):
            raise field.Conflict('request_reused')
        payload = sharing.sample_payload(sample)
        result = {'packet': sharing.receipt(sample), 'payload': payload,
                  'observed_at': field.iso(sample.observed_at), 'kind': sample.kind}
        if not previous:
            WorkReceipt.objects.create(event=event, actor=request.user, request_id=rid, digest=digest,
                command=cmd, share=sample.share, result={'packet_id': str(sample.pk), 'raw_in_receipt': False})
        return Response(result)


class Report(WorkView):
    def get(self, request, event_id):
        event = self.event(request, event_id)
        return Response(reporting.timeline(event, request.query_params))


class Evidence(WorkView):
    @transaction.atomic
    def post(self, request, event_id):
        self.actor(request)
        event = get_object_or_404(Event.objects.select_for_update(), pk=event_id)
        field.teacher(event, request.user)
        field.keys(request.data, ('request_id', 'refs'))
        rid = field.uid(request.data['request_id'])
        digest = field.digest(request.data)
        old = WorkReceipt.objects.filter(actor=request.user, request_id=rid).first()
        if old:
            if old.event_id != event.pk or old.digest != digest:
                raise field.Conflict('request_reused')
            return Response(old.result)
        rows = services.evidence(event, request.data['refs'])
        rows.sort(key=lambda row: row.get('estimated_phone_time') or row.get('observed_at') or row['received_at'])
        result = {'event_id': str(event.pk), 'request_id': rid, 'evidence': rows,
                  'capture_latency_unknown': True, 'semantic_analysis': 'not_connected'}
        WorkReceipt.objects.create(event=event, actor=request.user, request_id=rid, digest=digest,
            command={'action': 'align_evidence', **request.data}, result=result)
        return Response(result)


class ShareSamples(WorkView):
    def get(self, request, event_id, share_id):
        event = self.event(request, event_id)
        share = get_object_or_404(StudentShare, event=event, pk=share_id)
        query = StudentSample.objects.filter(share=share)
        before = request.query_params.get('before')
        if before:
            from django.db.models import Q
            moment = field.instant(request.query_params.get('before_time'))
            query = query.filter(Q(observed_at__lt=moment) | Q(observed_at=moment, pk__lt=field.uid(before)))
        rows = list(query.order_by('-observed_at', '-pk')[:101])
        return Response({'samples': [{**sharing.receipt(row), 'kind': row.kind,
             'observed_at': field.iso(row.observed_at), 'sequence': row.sequence,
             'boot_id': str(row.boot_id)} for row in rows[:100]],
             'next': {'before':str(rows[99].pk),'before_time':field.iso(rows[99].observed_at)} if len(rows)>100 else None})


from rest_framework.authentication import SessionAuthentication


class StudentBatchSessionAuthentication(SessionAuthentication):
    def enforce_csrf(self, request):
        # Django sees JSON as non-form data and checks the standard CSRF header.
        # The normal DRF POST accessor eagerly decodes JSON before this view can
        # apply its separate 256KiB envelope bound. Keep standard origin checks.
        return super().enforce_csrf(request._request)


class SampleBatch(WorkView):
    authentication_classes = [StudentBatchSessionAuthentication]

    def post(self, request, event_id, share_id):
        from fieldops.batch import packets, sha, LIMIT
        from observations.json_input import InvalidJSONInput
        self.actor(request)
        if request.content_type.split(';')[0] != 'application/json':
            field.bad('batch_content_type')
        raw = request.stream.read(LIMIT+1) if request.stream is not None else b''
        digest = sha(raw)
        if request.headers.get('X-Content-SHA256', digest) != digest:
            field.bad('batch_digest_mismatch')
        try:
            items = packets(raw)
        except (InvalidJSONInput, ValueError, RecursionError):
            field.bad('invalid_batch')
        return Response({'version':2, 'wire_sha256':digest,
                         'receipts':sharing.ingest_batch(event_id,share_id,request.user,items)})
