"""Experimental local reconstruction result envelope; provenance, not acceptance."""
import argparse
import hashlib
import itertools
import json
import re
from pathlib import Path, PurePosixPath

from capture_reader import (AUXILIARY_STREAMS, DEPTH_FIELDS, GEOMETRY_STREAMS, POSE_FIELDS,
                            VIDEO_FIELDS, integer, read_capture, rows, transform)
from reconstruction_plan_score import segment as wall_segment

SOURCE_NAMES = sorted({"manifest.json", "complete.json", "poses.csv", "wifi.csv", "depth.csv",
                       "depth.bin", "video_clips.csv", "video_config.bin", "video.csv", "video.bin"}
                      | {k+".jsonl" for k in AUXILIARY_STREAMS}
                      | {k+ext for k in GEOMETRY_STREAMS for ext in (".csv",".bin")})
INPUTS = {"poses","raw_depth","smoothed_depth","video","feature_points","planes"}
ROLES = {"surface_points":"derived_geometry_candidate","mesh":"derived_geometry_candidate",
         "wall_proposals":"derived_plan_candidate","pose_solution":"derived_pose_candidate",
         "gaussian_splat":"appearance_only"}
MANIFEST = "reconstruction.json"


def digest(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError("Artifact/source is not a regular local file")
    before = path.stat()
    with path.open("rb") as stream:
        value = hashlib.file_digest(stream, "sha256").hexdigest()
    after = path.stat()
    if (before.st_size,before.st_mtime_ns,before.st_ino) != (after.st_size,after.st_mtime_ns,after.st_ino):
        raise ValueError("File changed during hashing")
    return dict(bytes=before.st_size,sha256=value)


def signature(root):
    result = {}
    for name in SOURCE_NAMES:
        path = root / name
        if path.is_symlink():
            raise ValueError("Capture source symbolic link is not allowed")
        if path.exists():
            if not path.is_file():
                raise ValueError("Invalid capture source file")
            stat = path.stat()
            result[name] = (stat.st_size,stat.st_mtime_ns,stat.st_ino)
    return result


def segment_counts(source, summary, selected):
    complete = summary["complete"]
    counts = dict.fromkeys(INPUTS,0)
    for row in itertools.islice(rows(source/"poses.csv",POSE_FIELDS,complete),summary["pose_count"]):
        if (integer(row,"segment")==selected and row["tracking"]=="TRACKING"
                and transform(row,"anchor_") is not None):
            counts["poses"] += 1
    for row in itertools.islice(rows(source/"depth.csv",DEPTH_FIELDS,complete),summary["depth_count"]):
        if integer(row,"segment")==selected:
            counts["raw_depth" if row["kind"]=="RAW" else "smoothed_depth"] += 1
    if summary.get("video_count",0):
        for row in itertools.islice(rows(source/"video.csv",VIDEO_FIELDS,complete),summary["video_count"]):
            if integer(row,"segment")==selected:
                counts["video"] += 1
    for kind,(fields,_) in GEOMETRY_STREAMS.items():
        count = summary["stream_status"].get(kind,{}).get("count",0)
        if count:
            for row in itertools.islice(rows(source/(kind+".csv"),fields,complete),count):
                if integer(row,"segment")==selected:
                    counts[kind] += 1
    return counts


def source_identity(source, selected, inputs):
    if type(selected) is not int or selected < 0:
        raise ValueError("Invalid selected anchor segment")
    if (not isinstance(inputs,list) or not inputs or len(set(inputs))!=len(inputs)
            or not set(inputs)<=INPUTS or not set(inputs)-{"poses"}):
        raise ValueError("Declare distinct calibrated geometry/image input sources")
    before = signature(source)
    summary = read_capture(source)
    if summary.get("unrecognized_streams"):
        raise ValueError("Unknown source streams; cannot fingerprint entire capture")
    counts = segment_counts(source,summary,selected)
    if counts["poses"]==0 or any(counts[k]==0 for k in inputs):
        raise ValueError("Selected segment lacks tracked anchor or declared input")
    files = {name:digest(source/name) for name in before}
    if signature(source)!=before:
        raise ValueError("Capture changed during verification")
    return dict(schema_version=1,segment=selected,anchor_coordinates="observed_anchor_relative_metres",
                capture_complete=summary["complete"],declared_inputs=sorted(set(inputs)|{"poses"}),
                segment_observations=counts,files=files)


def local_artifact(root,name):
    if not isinstance(name,str):
        raise ValueError("Artifact path must be a relative filename")
    relative = PurePosixPath(name)
    if (not name or relative.is_absolute() or ".." in relative.parts or
            relative.as_posix()!=name or name==MANIFEST or "\\" in name):
        raise ValueError("Unsafe artifact path")
    path = root
    for part in relative.parts:
        path = path/part
        if path.is_symlink():
            raise ValueError("Artifact symbolic link is not allowed")
    if not path.resolve().is_relative_to(root.resolve()) or not path.is_file():
        raise ValueError("Artifact outside package or missing")
    return path


def verify_plan(path):
    data = json.loads(path.read_text())
    for key in ("walls_xz_m","doors_xz_m"):
        if not isinstance(data.get(key),list):
            raise ValueError("Plan candidate requires explicit wall and door lists")
        for line in data[key]:
            wall_segment(line)


def evidence_metadata(evidence, models):
    if evidence not in ("measured", "learned_assisted") or not isinstance(models,list):
        raise ValueError("Invalid artifact evidence")
    if (evidence=="learned_assisted") != bool(models):
        raise ValueError("Learned-assisted artifact requires model provenance; measured has none")
    seen=set()
    for model in models:
        if (not isinstance(model,dict) or set(model)!={"name","weights_sha256"}
                or not isinstance(model["name"],str) or not model["name"].strip()
                or not isinstance(model["weights_sha256"],str)
                or re.fullmatch(r"[0-9a-f]{64}",model["weights_sha256"]) is None):
            raise ValueError("Invalid learned model provenance")
        key=(model["name"],model["weights_sha256"])
        if key in seen:
            raise ValueError("Duplicate learned model provenance")
        seen.add(key)
    return dict(evidence=evidence,models=models)


def artifact_records(root, specifications):
    records = []
    kinds, names = set(),set()
    for spec in specifications:
        kind,name=spec["kind"],spec["path"]
        evidence=evidence_metadata(spec["evidence"],spec["models"])
        if kind not in ROLES or kind in kinds or name in names:
            raise ValueError("Unknown or duplicate artifact kind/path")
        path = local_artifact(root,name)
        if kind=="wall_proposals":
            verify_plan(path)
        records.append(dict(kind=kind,path=name,role=ROLES[kind],**evidence,**digest(path)))
        kinds.add(kind)
        names.add(name)
    if not records:
        raise ValueError("At least one derived artifact required")
    # Explicit standalone package: never silently include raw images, extra files
    # or paths not declared by the creator.
    for path in root.rglob("*"):
        if path.is_symlink():
            raise ValueError("Unexpected symbolic link in package")
        if path.is_file() and path.relative_to(root).as_posix() not in names|{MANIFEST}:
            raise ValueError("Undeclared file in artifact package")
    return records


def result_metadata(engine,version,settings,status,pose_basis,records):
    if (not isinstance(engine,str) or not engine.strip() or not isinstance(version,str)
            or not version.strip() or not isinstance(settings,dict)
            or status not in ("complete","partial") or pose_basis not in ("recorded","refined")):
        raise ValueError("Invalid declared engine metadata")
    json.dumps(settings,allow_nan=False)
    if (pose_basis=="refined") != any(r["kind"]=="pose_solution" for r in records):
        raise ValueError("Refined pose basis requires one explicit pose solution")
    return dict(engine=engine,version=version,settings=settings,status=status,
                pose_basis=pose_basis,candidate_only=True)


def distinct(source,root):
    a,b=source.resolve(),root.resolve()
    if a.is_relative_to(b) or b.is_relative_to(a) or not root.is_dir():
        raise ValueError("Use a separate existing derived package directory")


def create_manifest(source,root,selected,inputs,engine,version,settings,status,pose_basis,specifications):
    source,root=Path(source),Path(root)
    distinct(source,root)
    output=root/MANIFEST
    if output.exists():
        raise FileExistsError(output)
    identity=source_identity(source,selected,inputs)
    records=artifact_records(root,specifications)
    metadata=result_metadata(engine,version,settings,status,pose_basis,records)
    data=dict(schema_version=1,source=identity,result=metadata,artifacts=records)
    with output.open("x",encoding="utf-8") as out:
        json.dump(data,out,indent=2,allow_nan=False)
        out.write("\n")
    return dict(artifacts=len(records),status=status,segment=selected,candidate_only=True)


def verify_manifest(source,root):
    source,root=Path(source),Path(root)
    distinct(source,root)
    path=root/MANIFEST
    if path.is_symlink() or not path.is_file():
        raise ValueError("Missing or unsafe result manifest")
    data=json.loads(path.read_text())
    if data.get("schema_version")!=1 or set(data)!={"schema_version","source","result","artifacts"}:
        raise ValueError("Unsupported reconstruction manifest")
    identity=data["source"]
    if source_identity(source,identity["segment"],identity["declared_inputs"])!=identity:
        raise ValueError("Source recording identity mismatch")
    records=artifact_records(root,data["artifacts"])
    if records!=data["artifacts"]:
        raise ValueError("Artifact content or role mismatch")
    m=data["result"]
    if result_metadata(m["engine"],m["version"],m["settings"],m["status"],m["pose_basis"],records)!=m:
        raise ValueError("Invalid result metadata")
    return dict(artifacts=len(records),status=m["status"],segment=identity["segment"],candidate_only=True)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    subs=parser.add_subparsers(dest="action",required=True)
    create=subs.add_parser("create")
    create.add_argument("source",type=Path)
    create.add_argument("package",type=Path)
    create.add_argument("--segment",type=int,required=True)
    create.add_argument("--input",choices=sorted(INPUTS),action="append",required=True)
    create.add_argument("--engine",required=True)
    create.add_argument("--version",required=True)
    create.add_argument("--settings",type=Path,required=True)
    create.add_argument("--status",choices=("complete","partial"),required=True)
    create.add_argument("--pose-basis",choices=("recorded","refined"),required=True)
    create.add_argument("--artifact",nargs=3,metavar=("KIND","RELATIVE_PATH","EVIDENCE"),action="append",required=True)
    create.add_argument("--model",nargs=3,metavar=("KIND","NAME","WEIGHTS_SHA256"),action="append",default=[])
    verify=subs.add_parser("verify")
    verify.add_argument("source",type=Path)
    verify.add_argument("package",type=Path)
    args=parser.parse_args()
    if args.action=="create":
        specs=[dict(kind=k,path=p,evidence=e,models=[]) for k,p,e in args.artifact]
        by_kind={s["kind"]:s for s in specs}
        for kind,name,sha in args.model:
            if kind not in by_kind:
                parser.error("Model refers to undeclared artifact")
            by_kind[kind]["models"].append(dict(name=name,weights_sha256=sha))
        result=create_manifest(args.source,args.package,args.segment,args.input,args.engine,args.version,
                               json.loads(args.settings.read_text()),args.status,args.pose_basis,specs)
    else:
        result=verify_manifest(args.source,args.package)
    print(json.dumps(result,indent=2))


if __name__=="__main__":
    main()
