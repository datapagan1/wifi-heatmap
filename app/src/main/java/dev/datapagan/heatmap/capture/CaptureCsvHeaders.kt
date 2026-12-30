package dev.datapagan.heatmap.capture

/** Shared capture-v1 CSV wire headers; reader and writer use the exact same bytes. */
internal const val POSE_HEADER =
    "id,elapsed_ns,frame_ns,segment,tracking,x,y,z,qx,qy,qz,qw," +
        "anchor_x,anchor_y,anchor_z,anchor_qx,anchor_qy,anchor_qz,anchor_qw," +
        "ground_y_m,plan_tx_m,plan_ty_m,plan_cos,plan_sin\n"
internal const val WIFI_HEADER =
    "id,elapsed_ns,wall_ms,pose_id,pose_age_ns,network,rssi_dbm,frequency_mhz,link_mbps," +
        "unchanged_ms,ap_identity_available,ping_ms,loss_pct,down_mbps,up_mbps,ping_outcome," +
        "ping_start_ns,ping_end_ns,speed_start_ns,speed_end_ns,plan_x_m,plan_y_m,height_m\n"
internal const val DEPTH_HEADER =
    "id,elapsed_ns,frame_ns,depth_ns,pose_id,segment,kind,width,height,fx,fy,cx,cy," +
        "offset,depth_bytes,confidence_bytes\n"

internal const val GEOMETRY_PREFIX = "id,elapsed_ns,frame_ns,segment,pose_id,"
internal const val POINT_HEADER = GEOMETRY_PREFIX + "point_ns,count,offset\n"
internal const val PLANE_HEADER =
    GEOMETRY_PREFIX +
        "plane_id,type,tracking,subsumed_by,x,y,z,qx,qy,qz,qw,extent_x,extent_z,count,offset\n"

internal const val VIDEO_CLIP_HEADER =
    "id,elapsed_ns,segment,codec,width,height,rotation_degrees,offset,bytes\n"
internal const val VIDEO_HEADER =
    "id,clip_id,elapsed_ns,frame_ns,segment,pose_id,pts_us,key_frame,fx,fy,cx,cy,offset,bytes\n"
