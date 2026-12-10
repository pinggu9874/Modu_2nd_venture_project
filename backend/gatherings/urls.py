from django.urls import path
from .workflow import Recovery, Rounds, RoundDetail, HistoryAudit
from .views import RosterActions, Events, State, Actions, Audit
urlpatterns = [path('events/<uuid:event_id>/recovery/',Recovery.as_view()),path('events/<uuid:event_id>/history/',Rounds.as_view()),path('events/<uuid:event_id>/history/audit/',HistoryAudit.as_view()),path('events/<uuid:event_id>/history/<uuid:round_id>/',RoundDetail.as_view()),path('events/<uuid:event_id>/roster/actions/',RosterActions.as_view()),path('events/',Events.as_view()),path('events/<uuid:event_id>/',State.as_view()),
               path('events/<uuid:event_id>/actions/',Actions.as_view()),path('events/<uuid:event_id>/audit/',Audit.as_view())]
