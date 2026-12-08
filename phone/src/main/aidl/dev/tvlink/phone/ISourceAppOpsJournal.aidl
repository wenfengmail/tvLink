package dev.tvlink.phone;
interface ISourceAppOpsJournal {
    boolean save(String record);
    boolean clear(String record);
    boolean renew(String record, long sequence, long now, long deadline);
}
