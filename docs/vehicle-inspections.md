# Required vehicle inspection media

Each inspection requires **14 photos and 1 general inspection video**:

- Front: photo1, photo2
- Back: photo1, photo2
- Left: photo1, photo2, photo3, photo4
- Right: photo1, photo2, photo3, photo4
- Inside: photo1, photo2
- General inspection: one video

Every item is mandatory. All media must be captured using the camera during the existing AM/PM inspection window in Asia/Manila. Video capture must finish within that window. Uploading may finish after the deadline when all capture timestamps are valid. Cancelling capture or missing any item keeps submission disabled. Older eight-photo records are incomplete under these requirements.

The record remains at `vehicleInspections/{date}/{period}/{normalizedPlate}/{driverUid}`. Photos are stored under `photos/{front|back|left|right|inside}/photoN`, each containing `url`, `publicId`, and `capturedAt`. The required video is stored at `video/{url, publicId, capturedAt}` in the same record. Driver, vehicle, trip, period, source, and submission metadata remain attached to the record. Only after all 15 uploads succeed is the complete record saved in one Firebase write. Trip checks require all 14 photo entries and the video with valid timestamps.

Cloudinary uses the existing unsigned `OLStar` preset, with resource type `image` for photos and `video` for the recording. The preset must allow video uploads as well as images. External account settings and production records were not changed. Admin consumers must display the additional left/right photos, inside photos, and the video URL.

Verify on a device: capture every slot, cancel a recording, retake a recording, rotate during capture, retry an interrupted upload, and cross the cutoff with complete versus incomplete media. A missing video, an older eight-photo record, or any missing/late capture must keep the trip requirement incomplete.
