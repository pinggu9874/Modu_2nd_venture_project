from django.urls import path
from .provision79 import EventCreate79
from . import views
from . import session_views
from . import device_views
from .reconciliation import Reconcile, login as reconciliation_login

urlpatterns = [
    path('event-create/',EventCreate79.as_view()),
    path('events/<uuid:event_id>/device-command-recovery/', device_views.DeviceCommandRecovery.as_view()),
    path('reconciliation/session/login/', reconciliation_login),
    path('events/<uuid:event_id>/sources/<uuid:source_id>/reconcile/', Reconcile.as_view()),
    path('events/<uuid:event_id>/sources/<uuid:source_id>/credentials/', device_views.Credentials.as_view()),
    path('events/<uuid:event_id>/sources/<uuid:source_id>/credentials/<uuid:credential_id>/revoke/', device_views.CredentialRevoke.as_view()),
    path('events/<uuid:event_id>/sources/<uuid:source_id>/credentials/<uuid:credential_id>/rotate/', device_views.CredentialRotate.as_view()),
    path('session/', session_views.session_status),
    path('session/login/', session_views.session_login),
    path('session/logout/', session_views.session_logout),
    path('events/', views.Events.as_view()),
    path('events/<uuid:event_id>/sources/', views.Sources.as_view()),
    path('events/<uuid:event_id>/sources/<uuid:source_id>/', views.SourceState.as_view()),
    path('events/<uuid:event_id>/sources/<uuid:source_id>/observations/', views.Observations.as_view()),
    path('events/<uuid:event_id>/sources/<uuid:source_id>/observations/<uuid:observation_id>/', views.ObservationDetail.as_view()),
    path('events/<uuid:event_id>/status/', views.InputStatus.as_view()),
]
