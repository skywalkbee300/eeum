# 사진 증분 동기화 누락 방지

팀 프로젝트 이후 개인 저장소에 반영한 백엔드 개선이다. 팀 원본과 운영 환경에는 적용하지 않았다.

## 문제

액자는 마지막 반영 로그 ID보다 큰 사진 변경분만 조회한다. 같은 가족의 사진 추가 요청 A와 B가 겹쳐 B의 높은 로그 ID가 먼저 커밋되면, 첫 조회에서 B만 반환되고 커서가 앞으로 이동한다. 이후 A가 커밋되어도 A의 로그 ID는 이미 커서보다 작아서 다음 조회에 포함되지 않는다. MQTT의 커밋 후 알림은 개별 트랜잭션의 커밋 이후 알림만 보장하므로 이 순서 역전은 막지 못한다.

## 변경

- [앨범 서비스](../backend/src/main/java/org/ssafy/eeum/domain/album/service/AlbumService.java): 단건·일괄 추가, 수정, 삭제가 로그 ID를 발급하기 전에 가족 행을 잠근다. 같은 가족의 요청만 커밋까지 기다리고, 수정·삭제 시 잠금 획득 후 대상 사진을 다시 잠금 조회한다.
- [동기화 서비스](../backend/src/main/java/org/ssafy/eeum/domain/iot/service/IotSyncService.java): 사진 로그를 ID 오름차순으로 읽어 변경분을 구성한다. 기존 커서 API와 커밋 후 MQTT 알림은 유지한다.

## 검증

개인 저장소의 기존 `develop` 커밋 `ebfde89`와 수정본을 각각 MySQL 8.4.13에 연결했다. 첫 번째 사진 등록의 커밋을 지연시킨 다음, 후속 요청과 동기화 조회를 실행했다.

| 구분 | A 커밋 전 첫 조회 | 두 요청 완료 후 다음 조회 |
| --- | --- | --- |
| 수정 전 | B만 반환, 커서 이동 | 변경 없음, A 누락 |
| 수정 후 | 변경 없음, 커서 유지 | A와 B 모두 반환 |

수정 후 같은 가족의 후속 요청은 행 잠금을 기다렸고, 다른 가족의 사진 등록은 완료됐다. 롤백 시 사진과 로그가 함께 사라지고, 삭제가 먼저 완료된 사진의 후속 수정은 추가 로그 없이 거절됨도 확인했다.

수정본은 테스트 4개를 통과했다. 아래 커서 값은 실측이며, 수정 후 다른 가족의 요청 역시 로그 ID를 발급받았으므로 최종 커서는 4다.

```text
before: cursor=1, interim=[second]@3, next=[]@3
after: cursor=1, interim=[]@1, next=[first, second]@4
```

Windows에서 JDK 21과 Docker Linux 엔진을 실행한 뒤, 저장소 루트에서 다음 명령으로 검증한다.

```powershell
./backend/scripts/test-album-sync.ps1
```

[테스트 코드](../backend/src/test/java/validation/AlbumSyncOrderingTest.java)는 동기화 컨트롤러 메서드를 직접 호출한다. 실제 액자, HTTP 인증, MQTT 브로커 전달 및 부하 검증은 포함하지 않았다. 이미 누락된 변경 이력을 복구하는 작업도 범위에 포함하지 않았다.
