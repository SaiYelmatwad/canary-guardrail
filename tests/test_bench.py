import sys; import os; sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'scripts')); from bench import metrics
o=lambda i,r,t,s:{"orderId":i,"releaseId":r,"cartId":i,"createdAt":f"2027-01-01T00:00:{s:02d}Z","totalPaise":t,"expectedPaise":100,"paymentPaise":t}
m=metrics([o("a","base",100,0),o("b","c",90,2),o("d","base",100,9)],{"violations":[{"orderId":"b"}]},{"evaluatedAt":"2027-01-01T00:00:05Z"},"c")
assert (m["blastRadiusPct"],m["timeToDetectSec"],m["recallPct"],m["rollbackLatencySec"])==(50.0,3.0,100.0,0),m; print("bench ok")
