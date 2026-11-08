DiskFixture uses actual isolated disk metadata, directory enumeration and content
streams behind BackendFileWorkspace. Fault hooks model partial/denied listing,
source changes and cancellation; no successful bytes or mutations are fabricated.
The remote-shaped adapter preserves exact qualified Locations but reads actual
controlled local bytes: it establishes facade/cost-policy behavior, not protocol
or provider acceptance. All direct paths here are test setup/verification only.
