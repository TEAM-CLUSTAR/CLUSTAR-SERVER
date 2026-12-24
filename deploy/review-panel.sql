-- 기존 PostgreSQL 환경에서 서버 배포 전 실행. 기존 유형 코드는 조회 시 한글로 변환한다.
ALTER TABLE review_finding DROP CONSTRAINT IF EXISTS review_finding_category_check;
ALTER TABLE memo ADD COLUMN IF NOT EXISTS review_stop_generation bigint;
ALTER TABLE review_finding ADD COLUMN IF NOT EXISTS replaced_text TEXT;
