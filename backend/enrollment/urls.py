from django.urls import path
from .views import TeacherEvents,Invites,Claim,Preview,Decision,Mine,Audit
urlpatterns=[path('preview/',Preview.as_view()),path('events/',TeacherEvents.as_view()),path('mine/',Mine.as_view()),path('claim/',Claim.as_view()),
             path('events/<uuid:event_id>/invitations/',Invites.as_view()),
             path('events/<uuid:event_id>/claim/',Claim.as_view()),
             path('events/<uuid:event_id>/invitations/<uuid:inv_id>/decision/',Decision.as_view()),
             path('events/<uuid:event_id>/audit/',Audit.as_view())]
