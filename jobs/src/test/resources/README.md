`jobs-schema-v1-completed-create.bin` was generated once by the production version-1
JournalCodec at the parent base, before this slice modified the codec. It records
one completed create at a fixed fictitious `/old-private-output` address, with no
file contents or credentials. The reconstruction test loads it through a real
FileJobJournal, verifies completed work is not replayed, and checks the committed
schema upgrade. Keep this prior-format fixture frozen rather than regenerating it
with the current encoder.
