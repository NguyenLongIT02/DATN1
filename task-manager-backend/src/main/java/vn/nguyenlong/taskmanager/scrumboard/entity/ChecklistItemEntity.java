package vn.nguyenlong.taskmanager.scrumboard.entity;

import jakarta.persistence.*;
import lombok.*;
import vn.nguyenlong.taskmanager.core.util.EntityBase;

@Entity
@Table(name = "tbl_card_checklist")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChecklistItemEntity extends EntityBase {

    @Column(name = "title", nullable = false)
    private String title;

    @Column(name = "is_checked", nullable = false)
    private boolean checked = false;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "card_id", nullable = false)
    @org.hibernate.annotations.OnDelete(action = org.hibernate.annotations.OnDeleteAction.CASCADE)
    private CardEntity card;
}
