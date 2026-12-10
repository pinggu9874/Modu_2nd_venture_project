from rest_framework.response import Response
from .device_auth import IsDevicePrincipal, DeviceAuthentication, credential_json, issue_credential, revoke_credential, ingest_device
from .serializers import ObservationInput
from .views import InputView
from .models import Source
from django.shortcuts import get_object_or_404
from rest_framework.exceptions import PermissionDenied, ValidationError


class Credentials(InputView):
    def get(self,request,event_id,source_id):
        source=self.source(event_id,source_id)
        return Response({'results':[credential_json(r) for r in source.credentials.order_by('-created_at','-id')]})

    def post(self,request,event_id,source_id):
        from .device_commands import execute
        result,status=execute(event_id,request.user,'issue',request.data,source_id)
        return Response(result,status=status)


class CredentialRevoke(InputView):
    def post(self,request,event_id,source_id,credential_id):
        if isinstance(request.data,dict) and 'request_id' in request.data:
            from .device_commands import execute
            result,status=execute(event_id,request.user,'revoke',request.data,source_id,credential_id)
            return Response(result,status=status)
        source=self.source(event_id,source_id)
        row=revoke_credential(source.id,credential_id,request.user,request.data)
        return Response({'credential':credential_json(row)})


class CredentialRotate(InputView):
    def post(self,request,event_id,source_id,credential_id):
        from .device_commands import execute
        result,status=execute(event_id,request.user,'rotate',request.data,source_id,credential_id)
        return Response(result,status=status)


class DeviceCommandRecovery(InputView):
    def post(self,request,event_id):
        from .device_commands import recover
        if request.headers.get('X-Workflow-Actor') != str(request.user.pk):
            raise PermissionDenied({'code':'actor_required'})
        return Response(recover(event_id,request.user,request.data))


class DeviceObservations(InputView):
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]

    def post(self,request,event_id,source_id):
        if request.user.source_id!=source_id:raise PermissionDenied('Credential scope mismatch.')
        source=get_object_or_404(Source,id=source_id,event_id=event_id)
        origin=request.headers.get('X-Input-Origin')
        if origin is not None:
            if origin!='software_fixture':raise ValidationError('Unsupported input origin.')
            if source.kind!='development':raise PermissionDenied('Software fixtures require a development source.')
        serializer=ObservationInput(data=request.data,context={'source':source})
        serializer.is_valid(raise_exception=True)
        row,created=ingest_device(request.user,event_id,source_id,serializer.validated_data)
        # Receipt only: bearer is not a read credential for historical observations.
        return Response({'id':str(row.id),'request_id':str(row.request_id),'event_id':str(event_id),
            'source':{'id':str(source_id)},'observed_at':row.observed_at.isoformat() if row.observed_at else None,
            'received_at':row.received_at.isoformat(),'created':created,'risk_state':'unknown'},status=201 if created else 200)


class DeviceControl(InputView):
    """Only own source admission state; no roster, teacher notes or observation reads."""
    authentication_classes=[DeviceAuthentication]
    permission_classes=[IsDevicePrincipal]

    def post(self,request,event_id,source_id):
        from django.db.models import F
        from django.utils import timezone
        from .models import DeviceCredential
        from .device_auth import eligible
        from rest_framework.exceptions import AuthenticationFailed
        if request.user.source_id!=source_id:raise PermissionDenied('Credential scope mismatch.')
        if request.data!={}:raise ValidationError('Empty control request required.')
        # A read-only admission snapshot. Credential, issuer, enabled source, event
        # and closure time come from one statement. Writes still revalidate in
        # their own transactions; a previous open response never authorizes a write.
        rows=DeviceCredential.objects.select_related('source__event__owner').annotate(
            control_ended_at=F('source__event__eventstate__ended_at'))
        row=get_object_or_404(rows,pk=request.user.credential_id,source_id=source_id,source__event_id=event_id)
        if not eligible(row,timezone.now()):raise AuthenticationFailed('Invalid device credential.')
        ended=row.control_ended_at
        return Response({'event_id':str(event_id),'source_id':str(source_id),
            'state':'closed' if ended else 'open','policy_version':'closure-v031',
            'ended_at':ended.isoformat() if ended else None})
