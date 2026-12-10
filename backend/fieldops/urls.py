from django.urls import path
from . import views as v
from .planning78 import StoragePlan
urlpatterns=[path('events/<uuid:event_id>/snapshot/',v.Snapshot.as_view()),path('events/<uuid:event_id>/commands/',v.Commands.as_view()),
 path('events/<uuid:event_id>/recover/',v.Recovery.as_view()),path('events/<uuid:event_id>/history/',v.History.as_view()),
 path('events/<uuid:event_id>/packets/',v.Packets.as_view()),path('events/<uuid:event_id>/packets/<uuid:packet_id>/read/',v.PacketRead.as_view()),
 path('events/<uuid:event_id>/students/<int:member_id>/clothing/',v.Clothing.as_view()),path('events/<uuid:event_id>/student-requests/',v.StudentRequests.as_view()),path('events/<uuid:event_id>/storage-plan/',StoragePlan.as_view())]

from .query79 import TeacherQuery79
urlpatterns += [path('events/<uuid:event_id>/query/',TeacherQuery79.as_view())]
