from django.urls import path
from .views import Results, ResultDetail, Reviews, ReviewRecovery

urlpatterns = [path('events/<uuid:event_id>/results/', Results.as_view()),
               path('events/<uuid:event_id>/results/<uuid:result_id>/', ResultDetail.as_view()),
               path('events/<uuid:event_id>/results/<uuid:result_id>/reviews/', Reviews.as_view()),
               path('events/<uuid:event_id>/results/<uuid:result_id>/reviews/recovery/', ReviewRecovery.as_view())]
