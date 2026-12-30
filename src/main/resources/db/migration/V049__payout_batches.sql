CREATE TABLE payout_batches (
 id uuid PRIMARY KEY, seller_id uuid NOT NULL, account_id uuid NOT NULL, claimed_by uuid NOT NULL REFERENCES users,
 amount bigint NOT NULL CHECK(amount>0), status text NOT NULL CHECK(status IN ('CLAIMED','PAID','CANCELLED')),
 reference varchar(120) UNIQUE, created_at timestamptz NOT NULL DEFAULT now(), closed_at timestamptz,
 FOREIGN KEY(seller_id,account_id) REFERENCES payout_accounts(seller_id,id)
);
CREATE TABLE payout_allocations (
 batch_id uuid REFERENCES payout_batches, settlement_id uuid REFERENCES settlements, amount bigint NOT NULL,
 active boolean NOT NULL DEFAULT true, PRIMARY KEY(batch_id,settlement_id)
);
CREATE UNIQUE INDEX single_active_allocation ON payout_allocations(settlement_id) WHERE active;
CREATE TABLE transfer_receipts(reference text PRIMARY KEY,transfer_id uuid UNIQUE NOT NULL);
INSERT INTO transfer_receipts SELECT payout_ref,id FROM settlements WHERE payout_ref IS NOT NULL;
