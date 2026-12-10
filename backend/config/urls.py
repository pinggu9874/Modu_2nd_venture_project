from django.urls import include, path
from health.views import healthz, readyz
from observations.device_views import DeviceObservations, DeviceControl
from observations.media_views import DeviceMedia, TeacherMediaReceipt
from fieldops.views import DevicePackets, DeviceFeed
from fieldops.device_cases78 import DeviceCases78
from fieldops.offline import OfflineDeposit,settings_view
from fieldops.batch import DevicePacketBatch
from fieldops.retention import TeacherCleanup,VerifyCleanup

urlpatterns = [path('api/healthz/', healthz), path('api/readyz/', readyz), path('api/input/', include('observations.urls')), path('api/risk/', include('risk_reviews.urls'))]
urlpatterns += [path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/observations/', DeviceObservations.as_view())]
urlpatterns += [path('api/field/events/<uuid:event_id>/sources/<uuid:source_id>/approve-cleanup/',TeacherCleanup.as_view()),
                path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/verify-cleanup/',VerifyCleanup.as_view())]

urlpatterns += [path('api/gather/', include('gatherings.urls'))]

urlpatterns += [path('api/enrollment/', include('enrollment.urls'))]
urlpatterns += [path('api/operations/', include('operations.urls'))]
urlpatterns += [path('api/work/', include('fieldwork.urls'))]
urlpatterns += [path('api/field/', include('fieldops.urls')),
 path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/field-packets-batch/',DevicePacketBatch.as_view()),
 path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/field-packets/', DevicePackets.as_view()),
 path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/field-feed/', DeviceFeed.as_view())]

urlpatterns += [path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/control/', DeviceControl.as_view())]
urlpatterns += [path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/media/', DeviceMedia.as_view()),
                path('api/input/events/<uuid:event_id>/sources/<uuid:source_id>/media-receipt/', TeacherMediaReceipt.as_view())]

urlpatterns += [path('api/field/events/<uuid:event_id>/offline-settings/',settings_view),path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/offline-deposit/',OfflineDeposit.as_view())]

from fieldops.operator import review
from fieldops.profiles import choose,StartStorage
urlpatterns += [path('api/field/events/<uuid:event_id>/storage-profile/',choose),
                path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/storage-start/',StartStorage.as_view())]
urlpatterns += [path('api/field/events/<uuid:event_id>/operator-review/',review)]
urlpatterns += [path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/field-cases/',DeviceCases78.as_view())]

from fieldops.query79 import DeviceQuery79
urlpatterns += [path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/query/',DeviceQuery79.as_view())]

from fieldops.teacher_offline80 import TeacherOffline80,DeviceTeacherOffline80
urlpatterns += [path('api/field/events/<uuid:event_id>/offline-checklist/',TeacherOffline80.as_view()),path('api/device/events/<uuid:event_id>/sources/<uuid:source_id>/offline-checklist/',DeviceTeacherOffline80.as_view())]
