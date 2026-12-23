from __future__ import annotations

import json
import logging
import os
import secrets
from contextlib import asynccontextmanager
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Query
from pydantic import BaseModel, Field
from sqlalchemy import case, func, or_, select
from sqlalchemy.orm import Session

from .service import ingest_claims, ingest_members, member_view, record_outcome
from .store import GoldenMember, Outcome, SessionLocal, initialize, status_snapshot


logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
logger = logging.getLogger("silver-lake")


@asynccontextmanager
async def lifespan(_: FastAPI):
    initialize()
    yield


app = FastAPI(title="Silver Lake Member Service", version="0.1.0", lifespan=lifespan)


def get_session():
    with SessionLocal() as session:
        yield session


def tenant_scope(
    x_tenant_id: str | None = Header(default=None),
    x_tenant_key: str | None = Header(default=None),
) -> str:
    tenant_id = (x_tenant_id or "").strip()
    if not tenant_id:
        raise HTTPException(status_code=400, detail="X-Tenant-ID header is required")
    if len(tenant_id) > 100:
        raise HTTPException(status_code=400, detail="X-Tenant-ID is too long")
    try:
        configured_keys = json.loads(os.getenv("TENANT_API_KEYS", "{}"))
    except json.JSONDecodeError as exc:
        raise HTTPException(status_code=503, detail="tenant key configuration is invalid") from exc
    if not isinstance(configured_keys, dict):
        raise HTTPException(status_code=503, detail="tenant key configuration must be a JSON object")
    if configured_keys:
        expected_key = configured_keys.get(tenant_id)
        if not expected_key or not x_tenant_key or not secrets.compare_digest(str(expected_key), x_tenant_key):
            raise HTTPException(status_code=401, detail="invalid tenant credentials")
    elif os.getenv("APP_ENV", "development").casefold() == "production":
        raise HTTPException(status_code=503, detail="tenant credentials are not configured")
    return tenant_id


class IngestRequest(BaseModel):
    source: str = Field(min_length=1, max_length=100)
    records: list[dict[str, Any]] = Field(min_length=1, max_length=1000)


class OutcomeRequest(BaseModel):
    member_key: str = Field(min_length=1, max_length=200)
    care_manager_id: str = Field(min_length=1, max_length=200)
    outcome: str = Field(min_length=1, max_length=100)
    details: dict[str, Any] = Field(default_factory=dict)


class SearchRequest(BaseModel):
    q: str = Field(min_length=1, max_length=100)
    page: int = Field(default=1, ge=1)
    page_size: int = Field(default=25, ge=1, le=100)


@app.get("/health/live")
def live():
    return {"status": "ok"}


@app.get("/health/ready")
def ready(session: Session = Depends(get_session)):
    try:
        session.execute(select(1))
    except Exception as exc:
        raise HTTPException(status_code=503, detail="database unavailable") from exc
    return {"status": "ready"}


@app.get("/admin/status")
def admin_status(tenant_id: str = Depends(tenant_scope), session: Session = Depends(get_session)):
    # Counts only: no member identifiers or PHI are exposed here.
    return status_snapshot(session, tenant_id)


@app.post("/v1/ingest/members")
def ingest(request: IngestRequest, tenant_id: str = Depends(tenant_scope), session: Session = Depends(get_session)):
    result = ingest_members(session, tenant_id, request.source, request.records)
    logger.info("ingest_completed tenant=%s source=%s accepted=%d duplicates=%d rejected=%d", tenant_id, request.source, result["accepted"], result["duplicates"], result["rejected"])
    return result


@app.post("/v1/ingest/claims")
def ingest_claim_batch(request: IngestRequest, tenant_id: str = Depends(tenant_scope), session: Session = Depends(get_session)):
    result = ingest_claims(session, tenant_id, request.source, request.records)
    logger.info("claims_ingest_completed tenant=%s source=%s accepted=%d duplicates=%d rejected=%d", tenant_id, request.source, result["accepted"], result["duplicates"], result["rejected"])
    return result


@app.get("/v1/members/{member_key}")
def get_member(member_key: str, tenant_id: str = Depends(tenant_scope), session: Session = Depends(get_session)):
    row = session.scalar(select(GoldenMember).where(GoldenMember.tenant_id == tenant_id, GoldenMember.member_key == member_key))
    if row is None:
        raise HTTPException(status_code=404, detail="member not found")
    return member_view(row)


@app.get("/v1/members")
def list_members(
    page: int = Query(default=1, ge=1),
    page_size: int = Query(default=25, ge=1, le=100),
    tenant_id: str = Depends(tenant_scope),
    session: Session = Depends(get_session),
):
    statement = select(GoldenMember).where(GoldenMember.tenant_id == tenant_id)
    total = session.scalar(select(func.count()).select_from(GoldenMember).where(GoldenMember.tenant_id == tenant_id)) or 0
    rows = session.scalars(statement.order_by(GoldenMember.member_key).offset((page - 1) * page_size).limit(page_size))
    return {"items": [member_view(row) for row in rows], "page": page, "page_size": page_size, "total": total}


@app.post("/v1/members/search")
def search_member_records(request: SearchRequest, tenant_id: str = Depends(tenant_scope), session: Session = Depends(get_session)):
    # Search terms stay in the request body so names, dates, and other member fields do not land in URLs.
    pattern = f"%{request.q.casefold()}%"
    statement = select(GoldenMember).where(
        GoldenMember.tenant_id == tenant_id,
        func.lower(GoldenMember.search_text).like(pattern),
    )
    total = session.scalar(select(func.count()).select_from(GoldenMember).where(
        GoldenMember.tenant_id == tenant_id,
        func.lower(GoldenMember.search_text).like(pattern),
    )) or 0
    rows = session.scalars(statement.order_by(GoldenMember.member_key).offset((request.page - 1) * request.page_size).limit(request.page_size))
    return {"items": [member_view(row) for row in rows], "page": request.page, "page_size": request.page_size, "total": total}


@app.get("/v1/care-managers/{care_manager_id}/worklist")
def worklist(
    care_manager_id: str,
    page: int = Query(default=1, ge=1),
    page_size: int = Query(default=25, ge=1, le=100),
    tenant_id: str = Depends(tenant_scope),
    session: Session = Depends(get_session),
):
    statement = select(GoldenMember).where(
        GoldenMember.tenant_id == tenant_id,
        GoldenMember.do_not_contact.is_(False),
        GoldenMember.enrollment_status.is_(None) | (GoldenMember.enrollment_status != "deceased"),
        or_(GoldenMember.care_manager_id.is_(None), GoldenMember.care_manager_id == care_manager_id),
    )
    risk_rank = case(
        (GoldenMember.risk_tier == "high", 0),
        (GoldenMember.risk_tier == "medium", 1),
        (GoldenMember.risk_tier == "low", 2),
        else_=3,
    )
    total = session.scalar(select(func.count()).select_from(GoldenMember).where(
        GoldenMember.tenant_id == tenant_id,
        GoldenMember.do_not_contact.is_(False),
        GoldenMember.enrollment_status.is_(None) | (GoldenMember.enrollment_status != "deceased"),
        or_(GoldenMember.care_manager_id.is_(None), GoldenMember.care_manager_id == care_manager_id),
    )) or 0
    rows = session.scalars(statement.order_by(
        GoldenMember.open_gap_count.desc(), risk_rank,
        case((GoldenMember.last_contact_at.is_(None), 0), else_=1),
        GoldenMember.last_contact_at.asc(), GoldenMember.member_key.asc(),
    ).offset((page - 1) * page_size).limit(page_size))
    members = [member_view(row) for row in rows]
    return {"items": members, "page": page, "page_size": page_size, "total": total}


@app.post("/v1/outcomes", status_code=201)
def create_outcome(request: OutcomeRequest, tenant_id: str = Depends(tenant_scope), session: Session = Depends(get_session)):
    member = session.scalar(select(GoldenMember).where(GoldenMember.tenant_id == tenant_id, GoldenMember.member_key == request.member_key))
    if member is None:
        raise HTTPException(status_code=404, detail="member not found")
    outcome = record_outcome(session, tenant_id, request.member_key, request.care_manager_id, request.outcome, request.details)
    return {"id": outcome.id, "member_key": outcome.member_key, "care_manager_id": outcome.care_manager_id, "outcome": outcome.outcome, "occurred_at": outcome.occurred_at.isoformat()}


@app.get("/v1/outcomes")
def list_outcomes(member_key: str | None = None, tenant_id: str = Depends(tenant_scope), session: Session = Depends(get_session)):
    statement = select(Outcome).where(Outcome.tenant_id == tenant_id)
    if member_key:
        statement = statement.where(Outcome.member_key == member_key)
    rows = session.scalars(statement.order_by(Outcome.occurred_at.desc()).limit(100))
    return [{"id": row.id, "member_key": row.member_key, "care_manager_id": row.care_manager_id, "outcome": row.outcome, "occurred_at": row.occurred_at.isoformat()} for row in rows]

