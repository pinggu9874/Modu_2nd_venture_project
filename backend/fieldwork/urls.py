from django.urls import path
from . import views

urlpatterns = [
    path('events/<uuid:event_id>/shares/<uuid:share_id>/samples-batch/', views.SampleBatch.as_view()),
    path('events/<uuid:event_id>/evidence/', views.Evidence.as_view()),
    path('events/<uuid:event_id>/shares/<uuid:share_id>/samples/', views.Samples.as_view()),
    path('events/<uuid:event_id>/shares/<uuid:share_id>/sample-list/', views.ShareSamples.as_view()),
    path('events/<uuid:event_id>/snapshot/', views.Snapshot.as_view()),
    path('events/<uuid:event_id>/commands/', views.Commands.as_view()),
    path('events/<uuid:event_id>/recovery/', views.Recovery.as_view()),
    path('events/<uuid:event_id>/report/', views.Report.as_view()),
    path('events/<uuid:event_id>/share-commands/', views.ShareCommands.as_view()),
    path('events/<uuid:event_id>/shares/', views.Shares.as_view()),
    path('events/<uuid:event_id>/shares/<uuid:share_id>/feed/', views.ShareFeed.as_view()),
    path('events/<uuid:event_id>/samples/<uuid:sample_id>/read/', views.SampleRead.as_view()),
]
