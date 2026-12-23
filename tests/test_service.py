from datetime import datetime, timezone

from sqlalchemy import create_engine, select
from sqlalchemy.orm import Session

from silver_lake_service.service import ingest_members, is_eligible, priority_score
from silver_lake_service.store import Base, GoldenMember


def database():
    engine = create_engine("sqlite://", connect_args={"check_same_thread": False})
    Base.metadata.create_all(engine)
    return engine


def test_replay_is_idempotent_and_tenant_scoped():
    engine = database()
    record = {"member_key": "SYN-M-1", "source_record_id": "src-1", "event_time": "2026-12-20T10:00:00Z", "risk_tier": "high"}
    with Session(engine) as session:
        first = ingest_members(session, "tenant-a", "eligibility", [record])
        replay = ingest_members(session, "tenant-a", "eligibility", [record])
        assert first["accepted"] == 1
        assert replay["duplicates"] == 1
        assert session.scalar(select(GoldenMember).where(GoldenMember.tenant_id == "tenant-b")) is None


def test_late_event_does_not_overwrite_newer_golden_record():
    engine = database()
    with Session(engine) as session:
        ingest_members(session, "tenant-a", "eligibility", [{"member_key": "SYN-M-2", "source_record_id": "src-2", "event_time": "2026-12-20T10:00:00Z", "risk_tier": "low"}])
        ingest_members(session, "tenant-a", "eligibility", [{"member_key": "SYN-M-2", "source_record_id": "src-2", "event_time": "2026-12-19T10:00:00Z", "risk_tier": "high"}])
        row = session.scalar(select(GoldenMember).where(GoldenMember.member_key == "SYN-M-2"))
        assert '"risk_tier":"low"' in row.payload


def test_queue_excludes_do_not_contact_and_deceased_and_prioritizes_open_gaps():
    assert not is_eligible({"contact_prefs": {"do_not_contact": True}})
    assert not is_eligible({"enrollment_status": "deceased"})
    higher_gap = {"member_key": "a", "open_gaps": 2, "risk_tier": "low"}
    lower_gap = {"member_key": "b", "open_gaps": 1, "risk_tier": "high"}
    assert priority_score(higher_gap) < priority_score(lower_gap)

