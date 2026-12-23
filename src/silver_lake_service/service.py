from __future__ import annotations

import hashlib
import json
import re
from datetime import datetime, timezone
from typing import Any

from sqlalchemy import select
from sqlalchemy.exc import IntegrityError

from .store import ClaimEvent, GoldenMember, IngestRun, Outcome, SourceEvent, utcnow


def parse_event_time(value: Any) -> datetime:
    if not value:
        return datetime(1970, 1, 1, tzinfo=timezone.utc)
    if isinstance(value, datetime):
        parsed = value
    else:
        text = str(value).strip().replace("Z", "+00:00")
        parsed = datetime.fromisoformat(text)
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed.astimezone(timezone.utc)


def stable_member_key(record: dict[str, Any]) -> str:
    explicit = record.get("member_key")
    if explicit:
        return str(explicit)
    dob = str(record.get("date_of_birth") or record.get("dob") or "").strip()
    # Preserve a deterministic fallback while requiring DOB to avoid broad name-only matches.
    aliases = {"bob": "robert", "bobby": "robert", "bill": "william", "liz": "elizabeth", "beth": "elizabeth"}
    name_parts = [str(record.get(k) or "").casefold().strip() for k in ("first_name", "last_name", "name")]
    if name_parts and name_parts[0] in aliases:
        name_parts[0] = aliases[name_parts[0]]
    identity = "|".join([p for p in name_parts if p] + [dob])
    if not dob or not any(name_parts):
        raise ValueError("record needs member_key or a name and date_of_birth")
    return "syn-" + hashlib.sha256(identity.encode("utf-8")).hexdigest()[:24]


def source_record_id(record: dict[str, Any]) -> str:
    value = record.get("source_record_id") or record.get("source_member_id") or record.get("record_id") or record.get("id")
    if value is not None and str(value).strip():
        return str(value)
    # A stable digest fallback makes the exact same exported row replay-safe.
    return "row-" + hashlib.sha256(json.dumps(record, sort_keys=True, separators=(",", ":")).encode()).hexdigest()[:24]


def member_columns(record: dict[str, Any]) -> dict[str, Any]:
    gaps = record.get("open_gaps") or record.get("care_gaps") or []
    gap_count = gaps if isinstance(gaps, int) else len(gaps) if isinstance(gaps, list) else 0
    prefs = record.get("contact_prefs") or {}
    appointment = record.get("appointment_within_14_days")
    if appointment is None:
        appointment = bool(record.get("next_appointment_at"))
    last_contact = record.get("last_contact_at")
    try:
        last_contact_at = parse_event_time(last_contact) if last_contact else None
    except (TypeError, ValueError):
        last_contact_at = None
    return {
        "care_manager_id": record.get("care_manager_id"),
        "open_gap_count": max(0, int(gap_count)),
        "risk_tier": str(record.get("risk_tier") or "low").casefold(),
        "last_contact_at": last_contact_at,
        "preferred_language": record.get("preferred_language"),
        "appointment_within_14_days": bool(appointment),
        "do_not_contact": bool(prefs.get("do_not_contact")),
        "enrollment_status": record.get("enrollment_status"),
        "search_text": " ".join(str(record.get(k) or "") for k in ("member_key", "first_name", "last_name", "name", "date_of_birth", "dob")).casefold(),
    }


def ingest_members(session, tenant_id: str, source: str, records: list[dict[str, Any]]) -> dict:
    accepted = duplicates = rejected = 0
    errors: list[dict[str, Any]] = []
    for index, record in enumerate(records):
        try:
            key = stable_member_key(record)
            event_time = parse_event_time(record.get("event_time") or record.get("updated_at") or record.get("last_contact_at"))
            record_id = source_record_id(record)
        except (ValueError, TypeError) as exc:
            rejected += 1
            errors.append({"index": index, "error": str(exc)})
            continue

        existing_event = session.scalar(select(SourceEvent).where(
            SourceEvent.tenant_id == tenant_id,
            SourceEvent.source == source,
            SourceEvent.source_record_id == record_id,
            SourceEvent.event_time == event_time,
        ))
        if existing_event:
            duplicates += 1
            continue

        current = session.scalar(select(GoldenMember).where(
            GoldenMember.tenant_id == tenant_id,
            GoldenMember.member_key == key,
        ))
        payload = json.dumps(record, separators=(",", ":"), sort_keys=True)
        columns = member_columns(record)
        session.add(SourceEvent(
            tenant_id=tenant_id, source=source, source_record_id=record_id,
            event_time=event_time, member_key=key, payload=payload,
        ))
        if current is None:
            session.add(GoldenMember(tenant_id=tenant_id, member_key=key, event_time=event_time, payload=payload, **columns))
        elif event_time > parse_event_time(current.event_time):
            current.event_time = event_time
            current.payload = payload
            for field, value in columns.items():
                setattr(current, field, value)
        accepted += 1

    session.add(IngestRun(tenant_id=tenant_id, source=source, accepted=accepted, duplicates=duplicates, rejected=rejected))
    try:
        session.commit()
    except IntegrityError:
        session.rollback()
        # Concurrent identical batches can race on the unique event key. A retry sees them as duplicates.
        return ingest_members(session, tenant_id, source, records)
    return {"accepted": accepted, "duplicates": duplicates, "rejected": rejected, "errors": errors}


def member_view(row: GoldenMember) -> dict:
    return {"member_key": row.member_key, **json.loads(row.payload), "record_event_time": row.event_time.isoformat()}


def is_eligible(member: dict) -> bool:
    prefs = member.get("contact_prefs") or {}
    return not bool(prefs.get("do_not_contact")) and str(member.get("enrollment_status", "")).casefold() != "deceased"


def priority_score(member: dict) -> tuple:
    gap_value = member.get("open_gaps") or member.get("care_gaps") or []
    if isinstance(gap_value, int):
        gaps = gap_value
    else:
        gaps = len(gap_value)
    risk_order = {"high": 0, "medium": 1, "low": 2}
    risk = risk_order.get(str(member.get("risk_tier", "low")).casefold(), 3)
    last_contact = member.get("last_contact_at")
    never_contacted = not last_contact
    try:
        contact = parse_event_time(last_contact) if last_contact else datetime.min.replace(tzinfo=timezone.utc)
    except (ValueError, TypeError):
        contact = datetime.min.replace(tzinfo=timezone.utc)
    return (-gaps, risk, 0 if never_contacted else 1, contact, str(member.get("member_key", "")))


def search_members(rows: list[GoldenMember], query: str) -> list[dict]:
    needle = re.sub(r"\s+", " ", query.casefold()).strip()
    if not needle:
        return []
    result = []
    for row in rows:
        member = member_view(row)
        searchable = " ".join(str(member.get(k, "")) for k in ("member_key", "first_name", "last_name", "name", "date_of_birth", "dob")).casefold()
        if needle in searchable:
            result.append(member)
    return result


def record_outcome(session, tenant_id: str, member_key: str, care_manager_id: str, outcome: str, details: dict) -> Outcome:
    result = Outcome(
        tenant_id=tenant_id, member_key=member_key, care_manager_id=care_manager_id,
        outcome=outcome, occurred_at=utcnow(), details=json.dumps(details or {}, separators=(",", ":")),
    )
    session.add(result)
    session.commit()
    session.refresh(result)
    return result


def ingest_claims(session, tenant_id: str, source: str, records: list[dict[str, Any]]) -> dict:
    accepted = duplicates = rejected = 0
    errors: list[dict[str, Any]] = []
    for index, record in enumerate(records):
        claim_id = record.get("claim_id") or record.get("id") or record.get("claim_number")
        if not claim_id:
            rejected += 1
            errors.append({"index": index, "error": "claim_id, id or claim_number is required"})
            continue
        found = session.scalar(select(ClaimEvent).where(
            ClaimEvent.tenant_id == tenant_id,
            ClaimEvent.source == source,
            ClaimEvent.claim_id == str(claim_id),
        ))
        if found:
            duplicates += 1
            continue
        session.add(ClaimEvent(
            tenant_id=tenant_id,
            source=source,
            claim_id=str(claim_id),
            member_key=str(record["member_key"]) if record.get("member_key") else None,
            payload=json.dumps(record, separators=(",", ":"), sort_keys=True),
        ))
        accepted += 1
    session.add(IngestRun(tenant_id=tenant_id, source=source, accepted=accepted, duplicates=duplicates, rejected=rejected))
    try:
        session.commit()
    except IntegrityError:
        session.rollback()
        return ingest_claims(session, tenant_id, source, records)
    return {"accepted": accepted, "duplicates": duplicates, "rejected": rejected, "errors": errors}

