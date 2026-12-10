from django.urls import path
from .views import Events, Snapshot, Cases, CaseDetail, CaseDisplayed, Commands, Recovery
from .event_report75 import EventReport
from .sos_feed76 import SosFeed

urlpatterns = [
    path('events/<uuid:event_id>/sos-feed/',SosFeed.as_view()),
    path('events/<uuid:event_id>/report/',EventReport.as_view()),
    path('events/<uuid:event_id>/cases/<uuid:case_id>/displayed/',CaseDisplayed.as_view()),
    path('events/',Events.as_view()),
    path('events/<uuid:event_id>/snapshot/',Snapshot.as_view()),
    path('events/<uuid:event_id>/cases/',Cases.as_view()),
    path('events/<uuid:event_id>/cases/<uuid:case_id>/',CaseDetail.as_view()),
    path('events/<uuid:event_id>/commands/',Commands.as_view()),
    path('events/<uuid:event_id>/recovery/',Recovery.as_view()),
]
